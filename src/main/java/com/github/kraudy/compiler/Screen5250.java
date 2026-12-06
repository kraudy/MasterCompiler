package com.github.kraudy.compiler;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;

import javax.net.ssl.SSLSocket;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ibm.as400.access.CharConverter;

/*
 * A 5250 display session over telnet (RFC 1205 / 2877, TLS on port 992), as a 3179-2 display (24 x 80): enough
 * of the 5250 data stream to show screens, fill input fields and press keys, so an agent can run and check
 * display file programs. The screen is kept as the IBM i wrote it (EBCDIC bytes, attribute bytes in place);
 * non-display fields (passwords) are never shown or typed into by the tools.
 */
final class Screen5250 implements AutoCloseable {
  private static final Logger logger = LoggerFactory.getLogger(Screen5250.class);

  /* telnet */
  private static final int IAC = 255, DONT = 254, DO = 253, WONT = 252, WILL = 251, SB = 250, SE = 240, EOR = 239;
  private static final int BINARY = 0, TIMING_MARK = 6, TERMINAL_TYPE = 24, END_OF_RECORD = 25;
  private static final String TERMINAL = "IBM-3179-2";
  static final String CLOSED_BY_IBMI = "the IBM i closed the connection";  // an orderly end, not a network error

  /* 5250 header opcodes and commands */
  private static final int OP_PUT_GET = 3, OP_SAVE = 4;
  private static final int ESC = 0x04;

  /* AID codes */
  static final int AID_ENTER = 0xF1, AID_HELP = 0xF3, AID_ROLL_DOWN = 0xF4, AID_ROLL_UP = 0xF5, AID_PRINT = 0xF6,
      AID_CLEAR = 0xBD, AID_QUERY = 0x88;

  /* A field the host defined with Start Field: an input field of the format table, or an output-only field (no FFW) */
  static final class Field {
    boolean input = true;
    int attrPos;  // the attribute byte before the field
    int start;
    int length;
    int ffw1;
    int ffw2;
    int attr;
    boolean mdt;

    Field copy() {
      Field c = new Field();
      c.input = input; c.attrPos = attrPos; c.start = start; c.length = length;
      c.ffw1 = ffw1; c.ffw2 = ffw2; c.attr = attr; c.mdt = mdt;
      return c;
    }

    boolean bypass()  { return (ffw1 & 0x20) != 0; }
    boolean hidden()  { return (attr & 0x07) == 0x07; }
    int shift()       { return ffw1 & 0x07; }  // 3 numeric only, 5 digits only, 7 signed numeric
    boolean numeric() { return shift() == 3 || shift() == 5 || shift() == 7; }
    boolean signed()  { return shift() == 7; }
    int adjust()      { return ffw2 & 0x07; }  // 5 right adjust zero fill, 6 blank fill, 7 mandatory fill
  }

  private static final class CcsidTable {
    final String[] toChar = new String[256];
    final java.util.Map<Character, Byte> toByte = new java.util.HashMap<Character, Byte>();

    CcsidTable(int ccsid) throws IOException {
      CharConverter converter = new CharConverter(ccsid);
      byte[] single = new byte[1];
      for (int b = 0x40; b < 0xFF; b++) {
        single[0] = (byte) b;
        String c = converter.byteArrayToString(single);
        toChar[b] = c.length() == 1 && !Character.isISOControl(c.charAt(0)) ? c : " ";
        if (c.length() == 1 && !toByte.containsKey(c.charAt(0))) toByte.put(c.charAt(0), (byte) b);
      }
    }
  }

  private static final java.util.concurrent.ConcurrentHashMap<Integer, CcsidTable> CCSID_TABLES =
      new java.util.concurrent.ConcurrentHashMap<Integer, CcsidTable>();

  private static CcsidTable ccsidTable(int ccsid) throws IOException {
    CcsidTable table = CCSID_TABLES.get(ccsid);
    if (table != null) return table;
    CcsidTable created = new CcsidTable(ccsid);
    CcsidTable prev = CCSID_TABLES.putIfAbsent(ccsid, created);
    return prev != null ? prev : created;
  }

  private static final java.util.concurrent.ScheduledExecutorService WATCH_SCHEDULER =
      java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "mc-5250-watch");
        t.setDaemon(true);
        return t;
      });

  private final Socket socket;
  private final InputStream in;
  private final OutputStream out;
  private final String[] toChar;
  private final java.util.Map<Character, Byte> toByte;
  private final Thread reader;
  private final Runnable onScreen;  // after each screen that waits for input: the watch file
  private final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ScheduledFuture<?>> watchTask =
      new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ScheduledFuture<?>>();
  private volatile boolean closing;

  private int rows = 24;
  private int cols = 80;
  private byte[] buffer = new byte[rows * cols];
  private final TreeMap<Integer, Field> fields = new TreeMap<Integer, Field>();  // input fields, by start
  private final TreeMap<Integer, Field> outputs = new TreeMap<Integer, Field>(); // output-only fields since Clear Unit, by start

  /* The host's records since the last key (screen raw: true), as they came: GDS header and data, telnet framing removed */
  static final int MAX_HOST_WRITES = 20, MAX_HOST_BYTES = 64 * 1024;
  private final Deque<byte[]> hostWrites = new ArrayDeque<byte[]>();
  private int hostBytes;
  private int hostDropped;

  /* What screen_open / screen_send record (record: true): the records in, the keys out with hidden values masked */
  interface Recorder {
    void incoming(byte[] record);
    void outgoing(String key, int row, int col, List<Object[]> fields);  // {row, col, value}
  }

  private Recorder recorder;
  private int address;
  private int cursor;
  private int pendingRead;      // the read command the IBM i waits on (0: none, it is busy)
  private boolean inputError;   // Write Error Code: the error line shows until the next key
  private byte[] errorLineSaved;
  private volatile String closedBy;
  private long lastChange;

  private Screen5250(Socket socket, int ccsid, Runnable onScreen) throws IOException {
    this.socket = socket;
    this.in = new java.io.BufferedInputStream(socket.getInputStream(), 8192);
    this.out = socket.getOutputStream();
    this.onScreen = onScreen;
    CcsidTable table = ccsidTable(ccsid);
    this.toChar = table.toChar;
    this.toByte = table.toByte;
    reader = new Thread(this::readLoop, "mc-5250");
    reader.setDaemon(true);
  }

  /* Connect (TLS unless told otherwise) and wait for the first screen: usually the sign-on display */
  static Screen5250 open(String host, int port, boolean tls, int ccsid, Runnable onScreen, int waitSeconds)
      throws Exception {
    Socket plain = new Socket();
    plain.connect(new InetSocketAddress(host, port), 15_000);
    Socket socket = plain;
    if (tls) {
      SSLSocket ssl = (SSLSocket) TrustStores.socketFactory().createSocket(plain, host, port, true);
      javax.net.ssl.SSLParameters params = ssl.getSSLParameters();
      params.setEndpointIdentificationAlgorithm("HTTPS");  // the certificate must name the host
      ssl.setSSLParameters(params);
      try {
        ssl.startHandshake();
      } catch (javax.net.ssl.SSLHandshakeException e) {
        plain.close();
        String why = String.valueOf(e.getMessage());
        if (why.contains("PKIX") || why.contains("certification path") || why.contains("No subject alternative")
            || why.contains("No name matching")) {
          throw new IOException("The IBM i's TLS certificate (" + host + ":" + port + ") is not trusted: " + why + ". MC trusts "
              + TrustStores.describe() + ". Set MC_TRUSTSTORE (in .vscode/mcp.json's env) to the CA certificate that "
              + "signed it (.pem / .cer, or a .jks / .p12 with MC_TRUSTSTORE_PASSWORD), or connect with the host name the "
              + "certificate names", e);
        }
        throw e;
      }
      socket = ssl;
    }
    Screen5250 screen = new Screen5250(socket, ccsid, onScreen);
    screen.reader.start();
    if (!screen.waitForInput(waitSeconds)) {
      String why = screen.closedBy;
      screen.close();
      throw new IOException(why != null ? why : "No screen from " + host + ":" + port + " in " + waitSeconds + " s");
    }
    return screen;
  }

  @Override
  public void close() {
    closing = true;
    java.util.concurrent.ScheduledFuture<?> pending = watchTask.getAndSet(null);
    if (pending != null) pending.cancel(false);
    try {
      socket.close();
    } catch (IOException ignored) {}
  }

  synchronized boolean closed() {
    return closedBy != null;
  }

  synchronized String closedBy() {
    return closedBy;
  }

  /* ---- what the tools see ---- */

  synchronized int rows() { return rows; }
  synchronized int cols() { return cols; }
  synchronized int cursor() { return cursor; }
  synchronized boolean waitingForInput() { return pendingRead != 0; }
  synchronized boolean inputError() { return inputError; }

  /* The screen as text: attribute bytes and non-display fields are blanks */
  synchronized List<String> lines() {
    List<String> lines = new ArrayList<String>();
    boolean hidden = false;
    for (int r = 0; r < rows; r++) {
      StringBuilder line = new StringBuilder(cols);
      for (int c = 0; c < cols; c++) {
        int b = buffer[r * cols + c] & 0xFF;
        if (b >= 0x20 && b <= 0x3F) {
          hidden = (b & 0x07) == 0x07;
          line.append(' ');
        } else if (hidden || b < 0x40 || b == 0xFF) {
          line.append(' ');
        } else {
          line.append(toChar[b]);
        }
      }
      lines.add(line.toString());
    }
    return lines;
  }

  synchronized List<Field> inputFields() {
    List<Field> list = new ArrayList<Field>();
    for (Field f : fields.values()) if (!f.bypass()) list.add(f);
    return list;
  }

  synchronized String value(Field f) {
    StringBuilder s = new StringBuilder();
    for (int i = f.start; i < f.start + f.length && i < buffer.length; i++) {
      int b = buffer[i] & 0xFF;
      s.append(b < 0x40 || b == 0xFF ? " " : toChar[b]);
    }
    return s.toString();
  }

  /* Every field the host defined, input and output-only, in screen order (copies) */
  synchronized List<Field> allFields() {
    TreeMap<Integer, Field> all = new TreeMap<Integer, Field>(outputs);
    all.putAll(fields);
    List<Field> copies = new ArrayList<Field>();
    for (Field f : all.values()) copies.add(f.copy());
    return copies;
  }

  /* The host's records since the last key, oldest first (copies) */
  synchronized List<byte[]> hostWrites() {
    List<byte[]> copies = new ArrayList<byte[]>();
    for (byte[] r : hostWrites) copies.add(r.clone());
    return copies;
  }

  /* screen raw: true, all taken at one moment: the reader thread changes nothing in between */
  static final class Raw {
    List<byte[]> hostWrites;
    int dropped;
    List<String> lines;
    int cols;
    List<Field> fields;
  }

  /* Atomic view snapshot: lines, cursor, state, and input fields with their current values in one lock */
  static final class Snapshot {
    List<String> lines;
    int cols;
    int cursor;
    String closedBy;
    boolean inputError;
    boolean waitingForInput;
    List<Field> fields;
    List<String> values;
  }

  synchronized Snapshot snapshot() {
    Snapshot s = new Snapshot();
    s.lines = lines();
    s.cols = cols;
    s.cursor = cursor;
    s.closedBy = closedBy;
    s.inputError = inputError;
    s.waitingForInput = pendingRead != 0;
    s.fields = new ArrayList<Field>(fields.size());
    s.values = new ArrayList<String>(fields.size());
    for (Field f : fields.values()) {
      if (f.bypass()) continue;
      Field copy = f.copy();
      s.fields.add(copy);
      s.values.add(copy.hidden() ? "" : value(copy));
    }
    return s;
  }

  synchronized Raw raw() {
    Raw raw = new Raw();
    raw.hostWrites = hostWrites();
    raw.dropped = hostDropped;
    raw.lines = lines();
    raw.cols = cols;
    raw.fields = allFields();
    return raw;
  }

  synchronized void record(Recorder to) {
    recorder = to;
  }

  /* A key goes: the records that answer it are the next screen's */
  private void startKey() {
    hostWrites.clear();
    hostBytes = 0;
    hostDropped = 0;
  }

  private void keepHostWrite(byte[] r) {
    hostWrites.addLast(r.clone());
    hostBytes += r.length;
    while (hostWrites.size() > 1 && (hostWrites.size() > MAX_HOST_WRITES || hostBytes > MAX_HOST_BYTES)) {
      hostBytes -= hostWrites.removeFirst().length;
      hostDropped++;
    }
  }

  /* ---- typing ---- */

  /* Field exit with 'text': the rest nulled, numeric and right-adjust fields right-aligned; sets MDT */
  synchronized void fill(Field f, String text) {
    if (f.bypass()) throw new IllegalArgumentException("That field is protected (output only)");
    int room = f.signed() ? f.length - 1 : f.length;
    boolean negative = false;
    if (f.signed() && text.trim().startsWith("-")) {
      negative = true;
      text = text.trim().substring(1);
    }
    if (f.numeric() || f.adjust() >= 5) text = text.trim();
    if (text.length() > room) {
      throw new IllegalArgumentException("'" + text + "' is longer than the field (" + room + " positions)");
    }
    byte[] bytes = encode(text);
    if (f.numeric()) {
      for (byte b : bytes) {
        int v = b & 0xFF;
        if (!(v >= 0xF0 && v <= 0xF9) && v != 0x40 && v != 0x4B && v != 0x6B && v != 0x60 && v != 0x4E) {
          throw new IllegalArgumentException("The field takes digits only, not '" + text + "'");
        }
      }
    }
    byte[] content = new byte[f.length];
    boolean right = f.numeric() || f.adjust() >= 5;
    byte pad = f.adjust() == 5 ? (byte) 0xF0 : f.adjust() == 6 ? (byte) 0x40 : (byte) 0x00;
    if (right) {
      java.util.Arrays.fill(content, 0, room, f.numeric() && pad == 0 ? (byte) 0x40 : pad);
      System.arraycopy(bytes, 0, content, room - bytes.length, bytes.length);
    } else {
      System.arraycopy(bytes, 0, content, 0, bytes.length);
    }
    if (f.signed()) content[f.length - 1] = negative ? (byte) 0x60 : (byte) 0x40;
    System.arraycopy(content, 0, buffer, f.start, f.length);
    f.mdt = true;
  }

  synchronized void moveCursor(int row, int col) {
    if (row < 1 || row > rows || col < 1 || col > cols) {
      throw new IllegalArgumentException("Cursor " + row + "," + col + " is outside the " + rows + "x" + cols + " screen");
    }
    cursor = (row - 1) * cols + (col - 1);
  }

  /* Reset: clears an input error so keys are taken again */
  synchronized void reset() {
    if (inputError && errorLineSaved != null) {
      System.arraycopy(errorLineSaved, 0, buffer, (rows - 1) * cols, cols);
    }
    inputError = false;
    errorLineSaved = null;
  }

  /* Press an AID key: the fields go to the IBM i as the pending read asked for */
  void press(int aid) throws IOException {
    press(aid, null);
  }

  /* key: its name for a recording (null: not recorded, e.g. the sign-on) */
  void press(int aid, String key) throws IOException {
    byte[] record;
    synchronized (this) {
      if (closedBy != null) throw new IOException("The session ended: " + closedBy);
      reset();
      if (pendingRead == 0) {
        throw new IllegalStateException("The IBM i is still working on the previous key (keyboard locked): call screen to wait for it");
      }
      ByteArrayOutputStream data = new ByteArrayOutputStream();
      data.write(cursor / cols + 1);
      data.write(cursor % cols + 1);
      data.write(aid);
      boolean withData = aid != AID_HELP && aid != AID_PRINT && aid != AID_CLEAR;
      boolean recording = recorder != null && key != null;
      List<Object[]> sent = recording ? new ArrayList<Object[]>() : null;  // for a recording: what went, hidden values masked
      if (withData) {
        boolean all = pendingRead == 0x42;  // Read Input Fields: every field, else the changed ones with their address
        for (Field f : fields.values()) {
          if (f.bypass() && !all) continue;
          if (!all && !f.mdt) continue;
          if (!all) {
            data.write(0x11);
            data.write(f.start / cols + 1);
            data.write(f.start % cols + 1);
          }
          byte[] content = fieldData(f);
          data.write(content, 0, content.length);
          if (recording) sent.add(new Object[] { f.start / cols + 1, f.start % cols + 1, f.hidden() ? "***" : value(f) });
        }
      }
      if (recording) recorder.outgoing(key, cursor / cols + 1, cursor % cols + 1, sent);
      startKey();
      pendingRead = 0;
      lastChange = System.currentTimeMillis();
      record = gds(0, OP_PUT_GET, data.toByteArray());
    }
    send(record);
  }

  /* Attention (the ATTN key): a header flag, no data */
  void attention() throws IOException {
    synchronized (this) {
      if (recorder != null) recorder.outgoing("Attn", cursor / cols + 1, cursor % cols + 1, new ArrayList<Object[]>());
      startKey();
      pendingRead = 0;
    }
    send(gds(0x40, 0, new byte[0]));
  }

  /* Wait until the IBM i asks for input again (and nothing more arrives for a moment); false on timeout */
  synchronized boolean waitForInput(int seconds) {
    long end = System.currentTimeMillis() + seconds * 1000L;
    while (closedBy == null) {
      long now = System.currentTimeMillis();
      if (pendingRead != 0 && now - lastChange >= 250) return true;
      if (now >= end) return false;
      long remaining = end - now;
      long waitMs = pendingRead == 0 ? remaining : Math.min(remaining, Math.max(1L, 250L - (now - lastChange)));
      try {
        wait(waitMs);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return false;
  }

  /* What a field sends: signed numeric without its sign position, the last digit's zone D when negative */
  private byte[] fieldData(Field f) {
    byte[] content = java.util.Arrays.copyOfRange(buffer, f.start, f.start + f.length);
    for (int i = 0; i < content.length; i++) if ((content[i] & 0xFF) < 0x40) content[i] = 0x40;
    if (!f.signed()) return content;
    byte[] digits = java.util.Arrays.copyOf(content, f.length - 1);
    if ((content[f.length - 1] & 0xFF) == 0x60 && digits.length > 0) {
      int last = digits[digits.length - 1] & 0xFF;
      if (last >= 0xF0 && last <= 0xF9) digits[digits.length - 1] = (byte) (0xD0 | (last & 0x0F));
    }
    for (int i = 0; i < digits.length; i++) if (digits[i] == 0x40) digits[i] = (byte) 0xF0;
    return digits;
  }

  private byte[] encode(String text) {
    byte[] bytes = new byte[text.length()];
    for (int i = 0; i < text.length(); i++) {
      Byte b = toByte.get(text.charAt(i));
      if (b == null) throw new IllegalArgumentException("'" + text.charAt(i) + "' has no EBCDIC code in this session's CCSID");
      bytes[i] = b;
    }
    return bytes;
  }

  /* ---- reading the IBM i ---- */

  private void readLoop() {
    ByteArrayOutputStream record = new ByteArrayOutputStream();
    String why = CLOSED_BY_IBMI;
    try {
      int b;
      while ((b = in.read()) >= 0) {
        if (b != IAC) {
          record.write(b);
          continue;
        }
        int cmd = in.read();
        if (cmd == IAC) {
          record.write(IAC);
        } else if (cmd == EOR) {
          byte[] r = record.toByteArray();
          record.reset();
          try {
            processRecord(r);
          } catch (Exception e) {
            logger.warn("5250: could not process a record ({} bytes): {}", r.length, e.toString());
          }
        } else if (cmd == DO || cmd == DONT || cmd == WILL || cmd == WONT) {
          negotiate(cmd, in.read());
        } else if (cmd == SB) {
          subnegotiation();
        }
      }
    } catch (IOException e) {
      why = "the connection ended: " + e.getMessage();
    }
    synchronized (this) {
      closedBy = why;
      notifyAll();
    }
  }

  private void negotiate(int cmd, int option) throws IOException {
    boolean wanted = option == BINARY || option == END_OF_RECORD || option == TERMINAL_TYPE || option == TIMING_MARK;
    if (cmd == DO) send(new byte[] { (byte) IAC, (byte) (wanted ? WILL : WONT), (byte) option });
    else if (cmd == WILL) send(new byte[] { (byte) IAC, (byte) (wanted ? DO : DONT), (byte) option });
  }

  private void subnegotiation() throws IOException {
    ByteArrayOutputStream sb = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) >= 0) {
      if (b == IAC) {
        int next = in.read();
        if (next == SE) break;
        sb.write(next);
      } else {
        sb.write(b);
      }
    }
    byte[] data = sb.toByteArray();
    if (data.length >= 2 && data[0] == TERMINAL_TYPE && data[1] == 1) {  // SEND
      ByteArrayOutputStream reply = new ByteArrayOutputStream();
      reply.write(new byte[] { (byte) IAC, (byte) SB, (byte) TERMINAL_TYPE, 0 });
      reply.write(TERMINAL.getBytes(StandardCharsets.US_ASCII));
      reply.write(new byte[] { (byte) IAC, (byte) SE });
      send(reply.toByteArray());
    }
    /* NEW-ENVIRON is refused (WONT), so the IBM i shows its sign-on display */
  }

  private synchronized void processRecord(byte[] r) throws IOException {
    keepHostWrite(r);
    if (recorder != null) recorder.incoming(r);
    if (r.length < 10) return;
    int dataStart = 6 + (r[6] & 0xFF);
    int opcode = r[9] & 0xFF;
    lastChange = System.currentTimeMillis();
    if (opcode == OP_SAVE && dataStart >= r.length) {
      sendLater(gds(0, OP_PUT_GET, saveScreen()));
      return;
    }
    int i = dataStart;
    while (i < r.length) {
      if ((r[i] & 0xFF) != ESC) {
        i++;
        continue;
      }
      if (i + 1 >= r.length) break;
      int command = r[i + 1] & 0xFF;
      i += 2;
      switch (command) {
        case 0x40:  // Clear Unit
          clear(24, 80);
          break;
        case 0x20:  // Clear Unit Alternate
          if (i < r.length) {
            int size = r[i++] & 0xFF;
            if (size == 0x00) clear(27, 132); else clear(24, 80);
          }
          break;
        case 0x50:  // Clear Format Table
          fields.clear();
          break;
        case 0x11:  // Write To Display
          i = writeToDisplay(r, i);
          break;
        case 0x21:  // Write Error Code
          i = writeErrorCode(r, i);
          break;
        case 0x22:  // Write Error Code To Window
          i = writeErrorCode(r, i + 2);
          break;
        case 0x42: case 0x52: case 0x82:  // Read Input Fields / MDT Fields / MDT Alternate
          i += 2;
          pendingRead = command == 0x82 ? 0x52 : command;
          notifyAll();
          if (onScreen != null) sendLaterRun(onScreen);
          break;
        case 0x72: case 0x83:  // Read Immediate (Alternate): the fields at once, no AID
          pendingRead = 0x52;
          sendLater(readImmediate());
          pendingRead = 0;
          break;
        case 0x62: case 0x66:  // Read Screen
          sendLater(gds(0, OP_PUT_GET, java.util.Arrays.copyOf(buffer, buffer.length)));
          break;
        case 0x02:  // Save Screen
          sendLater(gds(0, OP_PUT_GET, saveScreen()));
          break;
        case 0x12:  // Restore Screen: the saved stream follows as commands
          break;
        case 0x23:  // Roll
          i = roll(r, i);
          break;
        case 0xF3:  // Write Structured Field
          i = structuredField(r, i);
          break;
        default:
          logger.info("5250: command {} not handled, rest of the record skipped", Integer.toHexString(command));
          i = r.length;
      }
    }
    notifyAll();
  }

  private void clear(int newRows, int newCols) {
    rows = newRows;
    cols = newCols;
    buffer = new byte[rows * cols];
    fields.clear();
    outputs.clear();
    address = 0;
    cursor = 0;
    inputError = false;
    errorLineSaved = null;
  }

  private int writeToDisplay(byte[] r, int i) {
    if (i + 1 >= r.length) return r.length;
    int cc1 = r[i] & 0xFF;
    int cc2 = r[i + 1] & 0xFF;
    i += 2;
    int reset = cc1 & 0xE0;
    for (Field f : fields.values()) {
      if (reset == 0x40 && !f.bypass()) f.mdt = false;
      if (reset == 0x60 || reset == 0xA0 || reset == 0xE0) f.mdt = false;
      boolean nullIt = (reset == 0x80 || reset == 0xC0) ? (!f.bypass() && f.mdt) : (reset == 0xA0 || reset == 0xE0) && !f.bypass();
      if (nullIt) java.util.Arrays.fill(buffer, f.start, Math.min(f.start + f.length, buffer.length), (byte) 0);
      if (reset == 0xC0 && !f.bypass()) f.mdt = false;
    }
    if ((cc2 & 0x08) != 0) inputError = false;
    boolean cursorSet = false;
    while (i < r.length && (r[i] & 0xFF) != ESC) {
      int b = r[i] & 0xFF;
      switch (b) {
        case 0x01: {  // Start Of Header: a new format
          int len = i + 1 < r.length ? r[i + 1] & 0xFF : 0;
          i += 2 + len;
          fields.clear();
          break;
        }
        case 0x02: {  // Repeat To Address
          int to = at(r[i + 1], r[i + 2]);
          byte c = r[i + 3];
          while (address <= to && address < buffer.length) buffer[address++] = c;
          i += 4;
          break;
        }
        case 0x03: {  // Erase To Address
          int to = at(r[i + 1], r[i + 2]);
          int len = r[i + 3] & 0xFF;
          while (address <= to && address < buffer.length) buffer[address++] = 0;
          i += 3 + len;
          break;
        }
        case 0x10: {  // Transparent Data
          int len = ((r[i + 1] & 0xFF) << 8) | (r[i + 2] & 0xFF);
          for (int k = 0; k < len && i + 3 + k < r.length; k++) put(r[i + 3 + k]);
          i += 3 + len;
          break;
        }
        case 0x11:  // Set Buffer Address
          address = at(r[i + 1], r[i + 2]);
          i += 3;
          break;
        case 0x12:  // Write Extended Attribute
          i += 3;
          break;
        case 0x13:  // Insert Cursor
          cursor = at(r[i + 1], r[i + 2]);
          cursorSet = true;
          i += 3;
          break;
        case 0x14:  // Move Cursor
          cursor = at(r[i + 1], r[i + 2]);
          cursorSet = true;
          i += 3;
          break;
        case 0x15: {  // Write To Display Structured Field (windows, scroll bars): skipped
          int len = ((r[i + 1] & 0xFF) << 8) | (r[i + 2] & 0xFF);
          i += 1 + Math.max(len, 2);
          break;
        }
        case 0x1D:  // Start Field
          i = startField(r, i + 1);
          break;
        default:
          put((byte) b);
          i++;
      }
    }
    if (!cursorSet && (cc2 & 0x40) == 0 && !fields.isEmpty()) {
      Field first = null;
      for (Field f : fields.values()) if (!f.bypass()) { first = f; break; }
      if (first != null && cursor == 0) cursor = first.start;
    }
    return i;
  }

  /* SF: [FFW 2 bytes [FCW 2 bytes ...]] attribute length(2); the address moves to the field's first position */
  private int startField(byte[] r, int i) {
    int attrPos = address;
    Field f = null;
    if (((r[i] & 0xFF) & 0xC0) == 0x40) {
      f = new Field();
      f.ffw1 = r[i] & 0xFF;
      f.ffw2 = r[i + 1] & 0xFF;
      f.mdt = (f.ffw1 & 0x08) != 0;
      i += 2;
      while (((r[i] & 0xFF) & 0xE0) != 0x20) i += 2;  // FCWs
    }
    int attr = r[i] & 0xFF;
    int length = ((r[i + 1] & 0xFF) << 8) | (r[i + 2] & 0xFF);
    i += 3;
    put((byte) attr);
    if (f == null) {  // no FFW: an output-only field
      f = new Field();
      f.input = false;
    }
    f.attrPos = attrPos;
    f.start = address;
    f.length = length;
    f.attr = attr;
    (f.input ? outputs : fields).remove(f.start);  // a field redefined at the same place
    (f.input ? fields : outputs).put(f.start, f);
    return i;
  }

  private int writeErrorCode(byte[] r, int i) {
    int line = (rows - 1) * cols;
    if (!inputError) errorLineSaved = java.util.Arrays.copyOfRange(buffer, line, line + cols);
    int saved = address;
    address = line;
    while (i < r.length && (r[i] & 0xFF) != ESC) {
      int b = r[i] & 0xFF;
      if (b == 0x13 || b == 0x11) {
        if (b == 0x13) cursor = at(r[i + 1], r[i + 2]); else address = at(r[i + 1], r[i + 2]);
        i += 3;
      } else {
        put((byte) b);
        i++;
      }
    }
    address = saved;
    inputError = true;
    if (pendingRead == 0) pendingRead = 0x52;  // the read before it still waits
    return i;
  }

  private int roll(byte[] r, int i) {
    int dir = r[i] & 0xFF;
    int top = (r[i + 1] & 0xFF) - 1;
    int bottom = (r[i + 2] & 0xFF) - 1;
    int lines = dir & 0x1F;
    boolean down = (dir & 0x80) != 0;
    for (int n = 0; n < lines; n++) {
      if (down) {
        for (int row = bottom; row > top; row--) System.arraycopy(buffer, (row - 1) * cols, buffer, row * cols, cols);
        java.util.Arrays.fill(buffer, top * cols, top * cols + cols, (byte) 0);
      } else {
        for (int row = top; row < bottom; row++) System.arraycopy(buffer, (row + 1) * cols, buffer, row * cols, cols);
        java.util.Arrays.fill(buffer, bottom * cols, bottom * cols + cols, (byte) 0);
      }
    }
    return i + 3;
  }

  private int structuredField(byte[] r, int i) throws IOException {
    int len = ((r[i] & 0xFF) << 8) | (r[i + 1] & 0xFF);
    int cls = i + 2 < r.length ? r[i + 2] & 0xFF : 0;
    int type = i + 3 < r.length ? r[i + 3] & 0xFF : 0;
    if (cls == 0xD9 && type == 0x70) sendLater(gds(0, 0, queryReply()));
    return i + Math.max(len, 2);
  }

  /* 5250 Query reply: a 3179-2 display on a controller that supports input fields everywhere */
  private byte[] queryReply() {
    byte[] q = new byte[61];
    q[0] = 0; q[1] = 0; q[2] = (byte) AID_QUERY;
    q[3] = 0; q[4] = 58;                        // length of what follows, with these two bytes
    q[5] = (byte) 0xD9; q[6] = 0x70; q[7] = (byte) 0x80;
    q[8] = 0x06; q[9] = 0x00;                   // controller: another 5250 emulator
    q[10] = 0x01; q[11] = 0x01; q[12] = 0x00;   // code level
    q[29] = 0x01;                               // a display
    byte[] type = { (byte) 0xF3, (byte) 0xF1, (byte) 0xF7, (byte) 0xF9 };  // "3179"
    System.arraycopy(type, 0, q, 30, 4);
    q[34] = (byte) 0xF0; q[35] = (byte) 0xF0; q[36] = (byte) 0xF2;      // model "002"
    q[37] = 0x02;                               // keyboard
    q[40] = 0x00; q[41] = 0x61; q[42] = 0x50; q[43] = 0x00;  // serial number
    q[44] = (byte) 0xFF; q[45] = (byte) 0xFF;   // input fields
    q[49] = 0x01; q[50] = 0x10;                 // 24 x 80, no extended attributes
    return q;
  }

  private byte[] readImmediate() {
    ByteArrayOutputStream data = new ByteArrayOutputStream();
    data.write(cursor / cols + 1);
    data.write(cursor % cols + 1);
    data.write(0);
    for (Field f : fields.values()) {
      if (!f.mdt || f.bypass()) continue;
      data.write(0x11);
      data.write(f.start / cols + 1);
      data.write(f.start % cols + 1);
      byte[] content = fieldData(f);
      data.write(content, 0, content.length);
    }
    return gds(0, OP_PUT_GET, data.toByteArray());
  }

  /* What Restore Screen gives back later: the screen and its fields rebuilt as a Write To Display */
  private byte[] saveScreen() {
    Field[] byAttr = new Field[buffer.length];
    for (Field candidate : fields.values()) {
      if (candidate.attrPos >= 0 && candidate.attrPos < byAttr.length) byAttr[candidate.attrPos] = candidate;
    }
    ByteArrayOutputStream s = new ByteArrayOutputStream(buffer.length + fields.size() * 10 + 32);
    s.write(ESC); s.write(0x12);
    s.write(ESC); s.write(rows == 27 ? 0x20 : 0x40);
    if (rows == 27) s.write(0x00);
    s.write(ESC); s.write(0x11); s.write(0x00); s.write(0x08);
    s.write(0x11); s.write(1); s.write(1);
    for (int pos = 0; pos < buffer.length; pos++) {
      Field f = byAttr[pos];
      if (f != null) {
        s.write(0x11); s.write(pos / cols + 1); s.write(pos % cols + 1);
        s.write(0x1D); s.write(f.ffw1 & ~0x08 | (f.mdt ? 0x08 : 0)); s.write(f.ffw2);
        s.write(f.attr); s.write(f.length >> 8); s.write(f.length & 0xFF);
        continue;
      }
      int b = buffer[pos] & 0xFF;
      s.write(b == 0x04 || (b > 0 && b < 0x20) ? 0x40 : b);
    }
    s.write(0x13); s.write(cursor / cols + 1); s.write(cursor % cols + 1);
    if (pendingRead != 0) { s.write(ESC); s.write(pendingRead); s.write(0); s.write(0); }
    return s.toByteArray();
  }

  private int at(byte row, byte col) {
    int a = ((row & 0xFF) - 1) * cols + ((col & 0xFF) - 1);
    return Math.max(0, Math.min(a, buffer.length - 1));
  }

  private void put(byte b) {
    if (address < buffer.length) buffer[address] = b;
    address = (address + 1) % buffer.length;
  }

  /* ---- sending ---- */

  /* A 5250 record: header (length, 12A0, flags, opcode), data, IAC EOR (single escaped buffer) */
  private static byte[] gds(int flags, int opcode, byte[] data) {
    ByteArrayOutputStream wire = new ByteArrayOutputStream(data.length + 16);
    int len = data.length + 10;
    writeEscaped(wire, (len >> 8) & 0xFF);
    writeEscaped(wire, len & 0xFF);
    writeEscaped(wire, 0x12);
    writeEscaped(wire, 0xA0);
    wire.write(0);
    wire.write(0);
    wire.write(0x04);
    writeEscaped(wire, flags & 0xFF);
    wire.write(0);
    writeEscaped(wire, opcode & 0xFF);
    for (byte b : data) writeEscaped(wire, b & 0xFF);
    wire.write(IAC);
    wire.write(EOR);
    return wire.toByteArray();
  }

  private static void writeEscaped(ByteArrayOutputStream wire, int b) {
    wire.write(b);
    if (b == IAC) wire.write(IAC);
  }

  /* Answers made while processing a record: sent in order */
  private void sendLater(byte[] bytes) {
    try {
      send(bytes);
    } catch (IOException e) {
      logger.warn("5250: could not answer the IBM i: {}", e.getMessage());
    }
  }

  /* Coalescing watch callback: cancels any pending watch update instead of spawning a thread per host write */
  private void sendLaterRun(Runnable r) {
    if (closing) return;
    java.util.concurrent.ScheduledFuture<?> next = WATCH_SCHEDULER.schedule(() -> {
      if (closing || closed()) return;
      try {
        r.run();
      } catch (Exception ignored) {}
    }, 300, java.util.concurrent.TimeUnit.MILLISECONDS);
    java.util.concurrent.ScheduledFuture<?> prev = watchTask.getAndSet(next);
    if (prev != null) prev.cancel(false);
    if (closing) next.cancel(false);
  }

  private void send(byte[] bytes) throws IOException {
    synchronized (out) {
      out.write(bytes);
      out.flush();
    }
  }

  /* AID for a key name: Enter, F1-F24, PageUp, PageDown, Help, Print, Clear; -1 when unknown */
  static int aid(String key) {
    String k = key.trim().toUpperCase(Locale.ROOT).replace(" ", "");
    switch (k) {
      case "ENTER":    return AID_ENTER;
      case "PAGEUP": case "ROLLDOWN": return AID_ROLL_DOWN;
      case "PAGEDOWN": case "ROLLUP": return AID_ROLL_UP;
      case "HELP":     return AID_HELP;
      case "PRINT":    return AID_PRINT;
      case "CLEAR":    return AID_CLEAR;
      default: break;
    }
    if (k.length() >= 2 && k.length() <= 3 && k.charAt(0) == 'F') {
      int n = 0;
      for (int i = 1; i < k.length(); i++) {
        char c = k.charAt(i);
        if (c < '0' || c > '9') return -1;
        n = n * 10 + (c - '0');
      }
      if (n >= 1 && n <= 24) {
        return n <= 12 ? 0x30 + n : 0xB0 + (n - 12);
      }
    }
    return -1;
  }
}
