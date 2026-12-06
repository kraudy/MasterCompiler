# Changelog

What changed in each release, for people updating MasterCompiler (MC) and for agents reading the setup guide.
Download any release from https://github.com/kraudy/MasterCompiler/releases.

## v0.3.61

- Smaller fat JAR (`12 MB` -> `8.74 MiB`, `-32%` entries), faster cold start (`--version` `-52%` time / `-18%` RSS,
  `--scan` `-36%` time), and lower runtime memory/CPU across CLI, MCP, scanner, SQL, and 5250 paths with full Java 8
  PASE compatibility:
  - Replaced `logback-classic` and `logback.xml` with a lightweight Java 8 SLF4J 2.0 provider (`McLogging`) supporting
    hierarchical levels and dynamic `System.out` redirection for `Stdio`/MCP, and trimmed unused `jt400` GUI/legacy
    packages in `maven-shade-plugin` with `ServicesResourceTransformer` preserving `java.sql.Driver` and SLF4J services.
  - Consolidated 52 scattered `ObjectMapper`/`YAMLFactory` allocations into lazy immutable holders (`Mappers`).
  - Pushed command/parameter/type metadata into declarative tables on `CompilationPattern` (`tryParse`, O(1) `hasParam`,
    `ALLOWED_PARAM_VALUES`, `CompCmd`/`ObjectType`/`SourceType` attributes), compact lazy `ParamMap`, cached `TargetKey`
    identity, and shared helpers in `Utilities`.
  - Eliminated quadratic and repeated work across `BuildTopoSort` (3-color DFS + Kahn `ArrayDeque`), `DiffPlanner`,
    `SourceScanner` (`walkFileTree` with `SKIP_SUBTREE` preserving file symlinks), `SourceNaming`, `SpecGenerator`,
    `TobiConverter`, `SourceLocator` (single-query copy resolution, parameterized `BOUND_SRVPGM_INFO`), and
    `DependencyAwareness` (per-run caches cleared in `finally`, `srvpgm`/`module` reverse indexes, `fileOverrideMap` fix).
  - Reduced allocations, round-trips, and blocking in `MasterCompiler` / `CommandExecutor` (single-query `JOBLOG_INFO`
    and `SPOOLED_FILE_INFO`), `SqlTools`, `RpcChannel` (direct UTF-8 streaming), `Screen5250` (`BufferedInputStream`,
    cached `CcsidTable`, lock-free `close()`, shared coalescing watch scheduler, deadline-based `waitForInput`),
    `McpServer`, and `SshMcpProxy`.
- Consolidated the unit test suite around domain-aligned suites and shared `TestFakes`, removing empty/grab-bag files,
  fixing skipped assertions and temp-dir leaks, and adding regression tests (440/440 unit tests passing).

## v0.3.60

- New CLI mode `--setup-ssh-key [--ssh-key <path>] [--dry-run]`: explicitly sets up SSH publickey authentication on
  IBM i PASE when no key is installed yet (ordinary connections remain unchanged and now point to `--setup-ssh-key`
  when signing on with a password).
  - Reuses an existing private key at `--ssh-key` / `IBMI_SSH_KEY` / `~/.ssh/mc_ibmi_ed25519` (never overwrites;
    derives `.pub` via `ssh-keygen -y` if missing), or generates a new dedicated Ed25519 key via `ssh-keygen`
    (checks Java 15+ support before generating).
  - When the key already existed locally, tests one publickey-only login first so idempotent re-runs need no password.
  - Otherwise signs on once with the password, verifies real `$HOME` ownership and `StrictModes` permissions (refusing
    group/world-writable homes without silently changing them), creates `~/.ssh` (`700`), locks against concurrent
    installs, validates existing `~/.ssh/authorized_keys` is ASCII/UTF-8 (refusing to corrupt EBCDIC files), merges by
    `(key type, blob)` while preserving comments and restricted options (`from=`, `command=`, `restrict`), writes
    atomically with `chmod 600` + UTF-8 CCSID 1208, and verifies publickey-only `exec` + `SFTP` on a fresh session.
  - Prints the private key path, SHA-256 fingerprint, and `--ssh-key` / `IBMI_SSH_KEY` usage (never prints the private
    key). `SshMcpProxy.isSecret` also excludes `mc_ibmi_*` key filenames from sync.

## v0.3.59

- New CLI mode `--pase '<cmd>'` (with repeatable `--send <file>`, repeatable `--get <relpath>`, `-o <dir>`,
  `--timeout <sec>` default 900, and `--dry-run`): sends files into an exclusive `0700` workspace under
  `<home>/mc/pase/run-<token>/work` (with a private `TMPDIR`), runs a PASE shell command directly over SSH with live
  raw stdout/stderr streaming and no project, YAML spec, or remote Java required, downloads `--get` outputs atomically
  on exit `0` (preserving the execute bit), and deletes the workspace once confirmed stopped.
  - `--send` reuses MC's PASE LF line-end conversion (`.sh`, `.bash`, `.ksh`, `.awk`, `.exp`, `.mk`, `Makefile`),
    UTF-8 CCSID 1208 tagging for text files, and watched `.part` SFTP upload; binaries go byte for byte.
  - `--timeout` is enforced on the IBM i itself in an isolated process group (`setsid`), sending `TERM` then `KILL`
    and exiting `124` even if the runner disconnects; CI cancellation triggers a fast remote stop and preserves the
    workspace path if termination cannot be confirmed.
  - Non-interactive by default (no prompts or `SSH_ASKPASS`), with MC logs separated onto stderr so stdout carries only
    the remote command's bytes.
- Explicit SSH key support via `--ssh-key <file>` / `IBMI_SSH_KEY` across all SSH paths (`--pase`, `--remote`,
  `--mcp --ssh`, `--download`, `--doctor`): publickey-only (no silent fallback to password, skips password prompts and
  `IBMI_PASSWORD_COMMAND`), fails fast locally on missing/unreadable/passphrase-encrypted keys or Ed25519 on Java < 15,
  and excludes the resolved key path from `--remote`/`--mcp --ssh` sync.
- When SSH authenticates with a password instead of a key, MC detects it directly (`SshTarget.usedPassword()`) and
  prints a one-time setup guide for switching to an SSH key (stderr and `--doctor`).
- `SignOnGuard` now separates key-only SSH sign-ons from password rejections so a key login neither gets blocked by nor
  clears a remembered rejected password (hard disabled/expired profile blocks still apply).
- `SshTarget.download` now uses a transfer stall watchdog (`MC_STALL_SECONDS`), atomic temp-file move, and IFS size
  verification (benefiting `--pase`, `--download`, and `download_file`).

## v0.3.58

- `find_object` no longer leaves SQL0418 (untyped parameter marker) in the joblog on every call. The authority
  check takes two typed system names (library, file), and it answers only for files, as the IBM i's SQL check does:
  `authorized` is whether you may read a file's data; other types have no `authorized` (the answer lists only objects
  you have some authority to). The check is prepared once per call, not once per object.
- `find_object`'s `resolvesTo`, `libraryList` and `libraryListPosition` take the whole library list in the order
  `*LIBL` searches it, the system part first. `find_export` with `program` finds a service program bound as `*LIBL`
  in QSYS (the runtime service programs) instead of saying it is not on MC's library list, and so do the other
  tools that resolve a name without a library. That resolution is one statement on the library list, not a search of every
  library with an authority check per object.
- `download_object`: a failed save says why. The escape message comes with the diagnostics before it, e.g. CPF3770
  with the CPF3760 that names the object you may not save. `run_command` failures, and a build target's failure line,
  include a message of type DIAGNOSTIC also when its severity is below 30 (CPF3760 is 20).
- `import_source` of a table, view or index whose recorded source member is gone gets its DDL from
  `QSYS2.GENERATE_SQL`, named after the object, instead of listing the member in `notImported`. That covers a table
  created by a script in the building job's QTEMP and a member deleted since. `recordedSource` names that member.
  MC no longer looks for a QTEMP member in its own QTEMP.

## v0.3.57

- `run_command` runs on a thread of its own, as a build does (wrong arguments are still refused before connecting). Past `wait` seconds (default 60, up to 120) it answers
  `running` with a `buildId` and goes on: `build_status` with it brings the answer, `whats_running` shows the job and
  `cancel` stops it. A command that hangs no longer holds the client's call until someone cancels it there.
- `run_command` takes `timeout` (seconds): past it the job is looked at (`timedOut`: status, call stack, locks,
  joblog) and the command stopped, cancel then ENDJOB, as a hook's timeout.
- `run_command` takes `pase: true`: `command` is then a PASE shell line, run by `/QOpenSys/usr/bin/sh -c` through
  QSH, without CL quoting. Its pipes are PASE pipes; Qshell's own pipes between PASE programs (`gzip -dc ... | tar xf
  -`) can hang, and the preview of a `QSH` command with `|` says so.
- While a build or a `run_command` holds the build job, the other tools that use it answer busy at once, saying what
  holds it and for how long, instead of waiting behind it. `ifs_read` and `ifs_list` still answer then, on the
  read-only connection (not with `--single-connection`), so a log can be read while the command runs.
- Over SSH, `status` lists `orphanedJobs`: the database jobs an earlier MC on the IBM i that did not end well (a hung
  command, a killed server) left serving this user, never this server's, a running session's or one back in its pool,
  with how to end them. Each MC there now writes its jobs in `~/mc/.mc/<session>.jobs`; one query, only when an ended
  session's file is there. Nothing is ended without the user. The Qshell and PASE jobs such a command started are not
  listed: MC's own process on the IBM i is a PASE job too and cannot be told from them; the note says where to look.
- `upload_file` takes `clean: true` with `extract: true`: the files under `to` the archive does not have (a static
  site's old content-hashed bundles) are deleted once every file of the archive is in place; the preview lists them
  in `wouldDelete`. Names are compared as the folder compares them (`/home` does not tell upper from lower case).
- More files are text, tagged UTF-8: `.css`, `.scss`, `.less`, `.mjs`, `.cjs`, `.jsx`, `.tsx`, `.svg`, `.map`,
  `.htm`, `.webmanifest`.
- `sql`: a named argument a routine does not have (SQ20483, SQLSTATE 4274K, e.g. a QSYS2 table function's filter)
  answers with that routine's parameter names, as SQL0206 answers with the tables' columns.

## v0.3.56

- `run_command` with `QSH` / `STRQSH`: what the Qshell command prints (stdout and stderr: `gcc`, `ld`, `make`) comes
  back in `output` (its last 200 lines; `outputLines` when there were more) with `exitStatus` (`signal` or
  `exception` when it did not end normally), instead of going to a
  QPRINT spooled file. MC sets `QIBM_QSH_CMD_OUTPUT` to a file of its own in `/tmp` for that call only, reads it,
  deletes it through the file system (also when a cancel ended the job) and puts the job's own value back. `success` stays the CL command's; `exitStatus` is the Qshell
  command's.
- New read-only tools, on the job's own connection (no sign-on of their own):
  - `ifs_read`: lines of an IFS stream file in one string (`startLine` / `maxLines`, or `tail`; up to 2000 lines and
    64 KB). The bytes are taken as UTF-8 when they are valid UTF-8, whatever CCSID the file is tagged with (a PASE
    `>` redirect writes UTF-8 into a file tagged EBCDIC), else in the tag's CCSID; `decodedAs` says which. A file over
    4 MB: its first 4 MB, or its last with `tail`. Where MC runs on the IBM i it reads the file itself (a tail seeks
    to the end); elsewhere through `IFS_READ_BINARY`. Symbolic links are followed (`linkTo`), as for `ifs_list`.
  - `ifs_list`: one level of an IFS folder, each entry's name, type, size, CCSID, mode (`755`), owner and change
    time.
- `upload_file`: the scripts PASE reads line by line (`.sh`, `.bash`, `.ksh`, `.awk`, `.exp`, `.mk`, `Makefile`)
  go with LF line ends, also inside an archive with `extract` (a CRLF from Windows left a `\r` in each line for
  `sh` and `ld -bE:`); the preview's `eol` says how many line ends change. `eol: keep` sends them as they are,
  `eol: lf` converts any text file. More files are text, tagged UTF-8 (CCSID 1208): `.exp`, `.cpp`, `.cc`, `.hpp`,
  `.rs`, `.toml`, `.awk`, `.mk`, `.bash`, `.ksh`, `.pl`, `.rb`, `.go`, `.ts`, `Makefile`. The tool says that several
  files go in one preview and one confirm as an archive with `extract`.

## v0.3.55

- `build` and `plan` take `deployedOnly` (with `files` or `since`, default off), and the command line `--deployed-only`
  (with `--since` or `--diff`): the changed targets always build, and a dependent whose object is not in its library
  (never built there, or deleted) is left out, a binding directory included (one in the library is recreated). The
  report lists them in `leftOut` (status `skipped`, with a `reason`); SQL objects, whose presence cannot be told, stay
  in. When the library cannot be checked everything builds and `deployedOnly` says so. It takes `--remote` too.
- `--confirm` (on a call, or on a `--mcp --socket` server for every client) fills `confirm: true` only in tools that
  have `confirm`. Before, it went into every call, and `screen_send` with `command` refused it (and an explicit
  `confirm: false`): typing a command failed on such a server whatever the client sent. `screen_send` now also lets
  a `confirm` pass, for an older server that still fills it.
- A build report no longer lists CPD000D ("Command ... not safe for a multithreaded job", a severity-30 diagnostic of
  MC's multithreaded job; the command still runs) among a target's `errors` or counts it in "(and N more in errors)".
  When it is all a failed target has, it stays: then it is the reason (the system refused the command).
- A `--mcp --socket` server says on stderr when it starts that it is for shell scripts: an agent uses MC as MCP tools
  from its client's entry. `--help`'s end, the setup skill and docs/Agents.md say that an agent that registered MC
  mid-session asks the user to restart the client (Claude Code: `/mcp`, or quit and `claude --continue`) instead of
  calling MC through a socket. The mastercompiler skill says where a failed build's report is in a `--rpc` answer
  (`.error.data.result`).

## v0.3.54

- `capabilities` takes `needs`, a list (each item of a wishlist or of feedback), and answers each in short in one
  call (what MC has for it, how, coverage; `need` given as a list does the same). Its own description now says to
  check every item there before proposing a feature or writing a wishlist: an item MC already has is not a wish.
- Inventories never list MC's own folders on the IBM i (`<home>/mc` with its jar and the project copies, and the
  project's `.mc`): they come and go with MC, so an inventory taken right after `open_project` is a true "before",
  and `stillNewSince` after `clean_remote` no longer lists MC's own copy. The answer names what it left out
  (`ifs.notListed`).
- `clean_remote` says for each jar whether this MC server uploaded it (a start-up touches a jar it finds, so its time
  does not tell): in its preview, in `done`, and in `remains.jars` with each other version's jar and when a start-up
  last took it.
- `inventory` `limit: 0` returns the counts only. `format` (`csv`, `json`, `md`) with `file` or `dest` writes every
  entry to a file on the PC (a row per object, member, file or folder, its list first, and the columns those entries
  have), as `sql` does, with the same `dest` checks, `confirm` and `bom`. `lists` keeps only some lists in the answer
  and the file, e.g. `lists: ["objects"]` with `format: "csv"` for a library's objects (`save` still keeps everything);
  with one list the file has no `list` column. `columns` picks the file's columns and their order. Without a project,
  `inventory` says why it needs one (a saved inventory lives in the project's `.mc/inventory`; one taken right after
  `open_project` is a true "before").
- `download_object` with `objects` and `eachObject: true` saves each object into its own save file in one call, as
  the CLI's `--download` does; the objects may be of several libraries, and a generic name or `*ALL` is each object
  it matches. Each object's own type is looked up first (OBJECT_STATISTICS), so the file is `LIB_OBJ.savf`, or
  `LIB_OBJ.TYPE.savf` when that name is there with several of the types asked, and `notFound` lists what is not
  there. A `dest` outside the project shows every file first and saves nothing until `confirm: true`.
- `build` and `plan` take `curlib` and `libl` for that call: the targets the spec names without a library go into
  `curlib`. They run after the spec's own library list hooks (CHGLIBL, CHGCURLIB, ADDLIBLE, RMVLIBLE, a `Cmd:` one
  too), so they win, and the job's library list comes back after the call (when that fails, the answer says so in
  `libraryListNotRestored` and the next call starts a new build job).
- A spec's `Cmd: CHGCURLIB CURLIB(LIB)` (or `CHGLIBL ... CURLIB(LIB)`) now counts when MC names the library of the
  modules and service programs the build creates for binding: it was read only from the hooks written as commands.
- `import_source` with `dest` takes `flat: true`: the files go into `dest` by name alone, without the
  `<LIB>/<SRCPF>/` folders (a second file of the same name is not copied, and is said).
- `find_export` with `program` says what a program or service program is bound to (modules, service programs and
  what each exports, the system's left out), and with `symbols` (its imports, from the binder listing or the
  prototypes it calls) which bound service program resolves each (one bound with `*LIBL` is looked up on MC's
  library list; `LIB/NAME *SRVPGM` tells a service program from a program of the same name). The catalog views MC
  reads list exports, not a program's imports, so they come in `symbols`. Data exports are found again: the IBM i calls them `*DTAEXP`, which `find_export`
  missed.
- Fixed (since v0.3.52): `find_object` with type `*LIB` listed every library on the system (OBJECT_STATISTICS of
  every library ignores the name for `*LIB`), each as library QSYS without its name, and checked the authority of
  each. Libraries are now looked up in QSYS by name, every entry carries its `name` (and `sqlName` when its SQL
  name differs: `LIBLIST`, `LIBRARY_LIST_INFO`), and a library's `libraryListPosition` is its own place on the
  library list.
- `upload_file`'s refusal for a folder the spec does not list says the spec is read at each call, and to take a folder
  added only for one task out again afterwards; the catalog says why there is no per-call folder.
- `capabilities`: "which spec / yaml is active" finds `status` (its `spec`); "build into another library / change the
  current library" finds `curlib` and `libl`; "objects of a library as csv" finds `inventory` with `lists`; new entry
  for a program's bindings. An entry MC does not do brings what MC has instead right after it (`related` in the
  catalog): "promote to production / to another library" brings `plan` and `build` with `curlib` and `libl`, and
  restoring a save file. Words most entries share (library, object, file) weigh less when ranking, and a need asked
  as one of an entry's needs is ranked first, so "build into another library" no longer comes up for any need that
  names a library. The inventory entries say to open the project first: the snapshot right after `open_project` is
  the true "before".

## v0.3.53

- `inventory` lists an IFS folder's folders too, and members' change times. `library: "*NONE"` lists only the `ifs`
  folder (no library, no sign-on for it). `since: NAME` alone lists what is new since a saved inventory and deletes
  nothing, e.g. to check a cleanup. Answers are paged: `counts` has each list's size, `more` what is left, `offset`
  and `limit` (default 200 per list) page through; `from: NAME` pages a saved inventory as it was saved (`save`
  with `offset` is refused: it would take a new one). A comparison that cannot be complete (a listing cut at 5000,
  the folder now a symbolic link or gone) says so in `incomplete`, and nothing in that folder is deleted.
- `clean` with `since` (and `clean_remote` with `since`) also deletes the empty IFS folders made since the
  inventory, deepest first, and never one that still holds something not going. What was there before and was
  created again (a rebuilt object, an EVFEVENT member a compile replaced) is named in `existedBefore`; members there
  before and rewritten in place are listed in `changedSince` and not deleted. Confirmed, `stillNewSince` lists what
  is still new after it. An inventory of only a folder cleans only there.
- `clean_remote`'s answer is the check after it: `sinceClean.stillNewSince` and `remains` say what is left, so no
  call (which would upload MC again) is needed to verify the cleanup.
- `sql` with `format` takes `dest` (a file or folder on the PC; outside the project only with `confirm: true`, a
  preview first and the query not run) and `bom: false` for a csv without the UTF-8 byte order mark (still on by
  default, for Excel). `import_source` takes `dest`: a folder the reference copies go to as well, by the same paths;
  outside the project only with `confirm: true`. Both write exactly where the dest was checked before they ran
  (a symbolic link changed meanwhile: nothing is written), and are marked destructive in their MCP hints, as the
  downloads are.
- `build` and `plan` `targets` (and `--target`) take `NAME.FILE` for any file of that name (DSPF, PF, LF, PRTF,
  TABLE, VIEW); an unknown type lists the valid ones.
- Over `--ssh`, the first start retries `java -version` (3 tries) before saying Java does not run on the IBM i.
- `capabilities`: new entries for `clean_remote` and for checking a cleanup or listing an IFS folder; `uploadSources`
  in the upload entry; "listado de compilacion" finds `spool`. The MCP instructions ask to check each item of a
  feedback or wishlist with `capabilities` before proposing it.
- `--help`: listing every tool through `--rpc --script -` works without `--mcp`; `--rpc --ssh --script -` lists the
  SSH server's tools, with `clean_remote`.

## v0.3.52

- A model can see what MC already does. A new `capabilities` tool takes a need in plain words (English or Spanish)
  and answers with the tool and its arguments (their own descriptions), an example, the CLI option or spec key, and
  whether MC covers it: `full`, `partial` (with its limits, e.g. comparing whole libraries) or `none` (e.g.
  promoting into production). Without `need` it lists the whole index. It is listed first and answers at once, with
  no connection and no project, also on a `--read-only` server and over `--ssh` (answered on the PC). From a shell:
  `--tool capabilities --args-json '{"need":"..."}'`.
- The MCP instructions now open with what MC does and the rule to ask `capabilities` before saying MC cannot do
  something, and end with an index of every capability, one line per area. Clients that show only tool names still
  get it.
- One catalog (`capabilities.yaml` in the jar) holds this and the skill's new "What MC already does" table. Tests
  check it against the real tools, arguments and options, require every tool to be in it, and check that 25 needs,
  worded as people ask, find the right entry.
- `--help`: `--mcp` no longer lists 7 of the tools; it points to `capabilities` and to listing every tool without a
  connection (`{"jsonrpc":"2.0","id":1,"method":"tools/list"}` through `--rpc --script -`). The `mastercompiler`
  skill's description now covers MC's tools as well as builds.

## v0.3.51

- `download_file` and `download_object` can write outside the project folder: a `dest` there (or one a symbolic
  link leads there) needs `confirm: true`. Without it the call is a preview and nothing is downloaded or copied for
  it: `wouldWrite`, `replaces` (bytes, modified) and `createsFolder`. In a `--batch` script give `confirm: true` on
  the call, or `--confirm`. Every such download is a JSON line in `.mc/downloads.log`. A `dest` in the project needs
  no confirm, as before. Never into a `.git` (a folder or a worktree's file) nor `~/.ssh`, `~/.gnupg`, `~/.aws`,
  `~/.kube`, even confirmed (`errorKind` REFUSED). A `dest` that is a symbolic link to a file replaces the link,
  not what it points to. The path is checked again before its folders are made, after, and before the file is put
  there; a `.mc` or `.mc/results` that a link leads out of the project or into a `.git` gets nothing written.
- The `dest` and the other arguments are checked before the call connects. A result says `downloaded: true` (a
  preview: `false`). The two tools are now marked destructive for MCP clients, since a confirmed `dest` can replace
  a file anywhere.

## v0.3.50

- Windows: a download `dest` through a symbolic link that leads out of the project is refused, as on Linux and
  macOS (the check now follows links on every system).

## v0.3.49

- `run_command` takes `ignoreErrors: ["CPF2105"]`, like `MONMSG`: when every escape message the command ended with
  is in the list, it succeeds (`success: true`, `ignored`, `ignoredError`). A `--batch` script then exits 0 after a
  `DLTF` of a file that is not there. Only escape messages count, read from the whole joblog (`ignoreMessages` does
  not hide them here), never a cancel or a lost job.
- `--protected-libs PRODLIB1,PRODLIB2` (or `MC_PROTECTED_LIBS`) adds libraries to the spec's `protectedLibs`, also
  for a throwaway project with no `mc-base.yaml`. Over `--ssh` and `--remote` MC on the IBM i gets the list. A
  `--script` or `--tool` run whose `run_command` would be refused for lack of `protectedLibs` now stops before SSH
  or any sign-on, saying why. A display command, a script that calls `open_project` first, and a `--socket` client
  are left to the server.
- `download_file` and `download_object` take `dest`: a path in the project folder (a file, or a folder it goes
  into), its folders made, instead of `.mc/results/`. Never outside the project or in `.git`, also through a
  symbolic link; checked before anything is saved on the IBM i. `replaced: true` when it replaced a file.
- `download_object` takes `dataCompression` (`*NO`, `*YES`, `*LOW`, `*MEDIUM`, `*HIGH`, `*DEV`: SAVOBJ `DTACPR`).
  Its description now says it replaces DLTF, CRTSAVF, SAVOBJ, download_file and DLTF: the save file is MC's own in
  QTEMP and is deleted even when a step fails.
- A failed compile says why in the target's `error` (`app.pgm.rpgle:7:5 RNF0637 An operand was expected ...`,
  else the compile's joblog, e.g. a binder failure), not "Target compilation failed". A `--rpc` error message
  carries it: `COMPILE_FAILED: LIB.APP.PGM.RPGLE: app.pgm.rpgle:7:5 RNF0637 ...`. The structured list stays in
  `targets[].errors` (`file`, `line`, `column`, `id`, `severity`, `message`).
- SQLRPGLE errors point at the source again, also inside a copybook. With `RPGPPOPT` the event file has two
  preprocessor steps (the RPG pre-pass into `QSQLPRE`, then SQL into `QSQLTEMP1`). Errors were mapped back one
  step only and showed as `QTEMP/QSQLPRE(OBJ)`, with the line off after a `/COPY`. Each step's output is now
  walked (its includes, the lines it added, the files' ends) and mapped back step by step. A walk that does not add
  up falls back to the previous line shift. Long names in `FILEIDCONT` records are read too.

## v0.3.48

- CL sources: a project command or `CALL` named inside a quoted string (`MSGDTA('... +` with the next line starting
  `ENDAPP ...`) is no longer a dependency. Such false dependencies could make a cycle.
- A dependency cycle is a JSON answer, not a bare `RuntimeException`: `error: "dependencyCycle"`, the `cycle`
  (only the targets in it), the `unresolved` targets and what to look at.
- `plan` no longer lists brand-new targets in `wouldReplace`: whether the object existed is taken before its (dry)
  compile. A build's "Deleted the existing *PF/*DTAARA ..." warning is no longer given for a new object either.
- A command's `PGM: DEVLIB/RUNAPP` (spec or `mc-base.yaml`) stays qualified in `CRTCMD ... PGM(...)`. It orders
  the command after that program target unless the library names another one.
- `build` and `plan` take `globalHooks: false`: the spec's global hooks are left out this time (all but CHGLIBL,
  CHGCURLIB and CHGCURDIR), for a quick rebuild of a few targets once a build ran them. The report counts them in
  `globalHooksLeftOut`.
- New spec setting `ignoreMessages: [CPF9898, CPF9897]`: message ids left out of every joblog MC reports (build
  report `errors` and `hookJoblog`, `run_command`, `joblog`), for another program's messages in MC's job such as a
  host server exit program's.
- A failed `RUNSQLSTM`, as a hook or with `run_command`, now carries its listing's messages (`SQL0104 record 1:
  ...`) and not only `SQL9010`. The listing is the one named after the source as the system shortens it
  (`mc-deploy_tables-48.sql`: `MC_DEPLOY_`), else the only SQL listing spooled while the command ran (`QSYSPRT` on
  some systems). A `RUNSQLSTM` target whose stream file name has a `-` now finds its listing too.
- `upload_file` takes `extract: true` for a `.zip`, `.tar`, `.tar.gz` or `.tgz`: its files and folders go into
  `to`, each written as a single upload is (`.part`, checked, renamed, text tagged UTF-8). Only files and folders,
  names that stay inside `to` (up to 1024 characters, 32 folders deep; `/home` does not tell `A.sql` from
  `a.sql`), folders that do not lead out of `uploadFolders`, up to 5000 entries and 512 MB unpacked; otherwise
  nothing is written. The archive is read once into a private folder: what is uploaded is what was checked. The tool's description now names `uploadSources` (folders on the PC
  beside the project, e.g. a workspace's shared sources).

## v0.3.47

- `clean` applies the spec's library list (its `curlib:` / `libl:`, CHGLIBL / CHGCURLIB) before it reads the current
  library, as a build does: as the first call of a new MCP session it no longer looks in the user profile's current
  library and finds nothing to delete. It refuses when that library is in `protectedLibs`.

## v0.3.46

- A quote inside a quoted parameter (`COMPILEOPT`, `TEXT`, `SRCSTMF`, ...) reaches the command doubled, as CL needs it:
  `COMPILEOPT: "INCDIR('src/rpglesrc') TGTCCSID(*JOB)"` (or with `''` as typed in CL) runs
  `COMPILEOPT('INCDIR(''src/rpglesrc'') TGTCCSID(*JOB)')`, not `...INCDIR('src/rpglesrc')...` (`CPD0020`). A `TEXT`
  with an apostrophe (`Customer's file`, also read from an existing object) no longer breaks the command. A value
  already written with four quotes per quote runs as before. Paths with an apostrophe keep it when MC reads them back.
- `OBJ`, `MODULE` and `TOFILE` put `*LIBL/` only before object names, not before special values (`*ALL`, `*SRVPGM`,
  `*IMMED`) or parts of an entry in parentheses. An `AddBndDirE` `Obj: "LIB/SRV *SRVPGM *IMMED"` runs as
  `OBJ((LIB/SRV *SRVPGM *IMMED))` (type and activation belong to the entry); `Obj: A B` stays two entries.
- `download_object` and `--download` save several objects into one save file: `objects: ["MYLIB/A", "MYLIB/B"]` (one
  library) or `--download MYLIB/A+B`, a generic name `MYLIB/ORD*`, or `MYLIB/*ALL`, with the types as before
  (`MYLIB_A+B.savf`, `MYLIB_ORD-.savf`, `MYLIB_-ALL.PGM.savf`).

## v0.3.45

- `--download` takes object types after `LIB/OBJ`: `MYLIB/CUST:FILE:DTAARA` (the `*` is optional, `ALL` for every
  object of that name). Without types it saves `*MODULE *PGM *SRVPGM` into `<LIB>_<OBJ>.savf` as before; with types
  the file is `<LIB>_<OBJ>.DTAARA.FILE.savf`, so two items of one object do not overwrite each other.
- `SAVOBJ` runs with `UPDHST(*NO)`: a download no longer changes the object's save history (last save date).
- New MCP tool `download_object` (`object`, `type`, `name`): MC's job saves the object into a save file in `QTEMP`
  (no library of yours is written), copies it into a stream file and it lands in `.mc/results/` as
  `<LIB>_<OBJ>[.TYPE].savf`; both copies are deleted. Over SSH on the open connection (no sign-on of its own), up to
  512 MB (the save file stops there instead of filling the disk). A *FILE in use by another job may be refused.
- MC on the IBM i deletes download copies (`.mc-stage-*` in its `.mc/results/`) left over an hour ago by a download
  whose wait ran out.

## v0.3.44

- A build no longer runs `CRTSRCPF` (and logs `Command failed` / `failed: CRTSRCPF`) for a source file that exists
  without members, e.g. `QDSPFSRC` after `clean` removed its members: MC looks for it in `QSYS2.SYSTABLES`, where
  `*CURLIB` and `*LIBL` resolve as on IBM i. A `CRTSRCPF` that fails for another reason now stops the target.
- `--scan --generate-only` keeps what `mc-base.yaml` declares: `protectedLibs`, `uploadFolders`, `uploadSources`,
  `hookTimeout`, `inquiryReply`, `connections`, hooks' `Cmd:` / `ignore` / `timeout`, a target's `recreate` and the
  libraries in `MODULE` / `OBJ` lists (they were left out of the written `build.yaml`).
- The build summary calls a built target's compile messages diagnostics: `built (1 diagnostic, max severity 30)`
  (e.g. `CPF5D04` from `CRTSRVPGM` on PUB400), not `built (1 errors)`; `status`, `success` and `errors` are unchanged.
- Over SSH, the source sync does not walk MC's own `.mc/` folder on the IBM i (fewer round trips per call).
- `clean_remote` and a project change end MC on the IBM i with an INFO line, not `ERROR Lost MasterCompiler`.
- `clean_remote` / `--clean-remote` keep the copy and the jar when the IBM i's processes cannot be listed (before,
  that counted as "no MC runs from it"). A new version's start-up removes an older jar only when no MC runs from it
  and no start-up took it in the last day, and a `.part` only when it is an hour old (a running upload keeps it).

## v0.3.43

- A scan names the files whose extension is a source type but that are not targets, and why, with the names that
  would make them targets (`opmprb.c (its name lacks the object type: name it OPMPRB.pgm.c or OPMPRB.module.c)`):
  one warning in the log and in the `plan` / `build` report, also in the error when no target is left.
- `SRCSTMF` of an OPM target (`CRTCLPGM`, `CRTRPGPGM`, DDS, ...) is no longer logged as `Rejected`: MC copies the
  stream file to a member. With `--no-migrate` a warning says which member is compiled instead.
- A `--tool` / `--script` run with no `--project` (the repository it started in is its project) writes the 5250
  watch file `.mc/screen.txt` to `~/.mastercompiler/.mc/`, not into that repository.

## v0.3.42

- `--script` takes a tool's name as the method (`{"id":1,"method":"run_command","params":{...}}`), as `--tool` and
  `--rpc` do; its answers stay MCP results unless `--rpc` is given. Elsewhere such a method gets `Method not found`
  with how to call that tool.
- Over SSH, `screen_open` with `confirm` waits for MC to start on the IBM i (a script's first call can be
  `screen_open`), so the session gets the build job's library list and CCSID; when that library list is not known it
  opens nothing and says why (`libraryList: false` neither waits nor starts MC: the user profile's own).

## v0.3.41

- `--socket <path> --wait-ready` waits for the server's start-up (over SSH `5/5 ready`) instead of polling `status`
  (`status` takes `wait: true`), and `--socket <path> --shutdown` ends the server after a running build or
  `run_command` ended; `--confirm` on `--mcp --socket` is every client's default (`--fail-fast` goes on the client
  call, or on the server with `--batch`); `--help` lists the server's and the client's options.
- `download_file` `member` (`LIB/FILE/MBR`, QTEMP's too: the `run_command` job's) and `toCcsid`: MC's job copies it
  as text (`CPYTOSTMF ... STMFCCSID(1208)` / `CPY ... TOCCSID`), downloads and deletes the copy. Downloads
  (`download_file`, `--fetch`) follow the umask instead of `0600`.
- A failed `run_command` says why: `error` (escape message, diagnostics once per id) and, for `CRTSQLCI` and the
  other SQL precompilers, `listing` (the spooled listing's messages); `--rpc` errors carry that line in `message`.
- `clean_remote` `since` (and `keep`): deletes what the session added since an inventory, then MC's files, in one call.

## v0.3.40

- Scripts and shell pipes (docs/Cli.md, "Scripts and shell pipes"): `--tool <name> [--args-json | --args-file]`
  (repeatable) and `--script <file|->` run the MCP tools over one IBM i connection and print one JSON line each;
  `--mcp --socket <path>` keeps a server up on a Unix domain socket (`--ready-fd`, `shutdown`), and `--socket <path>`
  is its client. Exit codes: `1` a call failed, `3` the socket server could not be reached.
- The MCP server answers every request once: on end of input it drains (`--exit-on-eof drain|abort`,
  `--drain-timeout`) instead of dropping calls in flight; `-32700` / `-32600` also over `--ssh`; `Content-Length` and
  multi-line JSON input.
- Tool results carry `structuredContent` and, when they failed, `_meta.errorKind`; `--rpc` returns the tool's JSON
  itself and failures as JSON-RPC errors; `--batch` (no dialogs or prompts, ordered answers, builds followed to the
  end), `--fail-fast`, `--confirm`.
- `-` for stdin / stdout: `--json -`, `--fetch <path> -o -`, `--sql -`, `--call-params -`; `--name=value` options.

## v0.3.39

- `screen_send` `command`: runs a CL command of up to 313 characters in a 5250 session (longer than a menu's
  153-position `===>` line opens `CALL QCMD` first from a CL command screen and types it there; `screen_open`'s
  `libraryList` uses the same path and returns with `F3`).
- `run_command` over SSH with `open_project` `sync: false` / `--no-initial-sync` syncs only the spec files so CL
  checks run on the existing MC job before the sources go up, and `protectedLibs` reads from the spec or base
  overlay without requiring sources first.

## v0.3.38

- `--max-sign-ons N`: a sign-on budget over the server's life (SSH, MC's connections on the IBM i, 5250); a call that
  needs one more is refused before it signs on. Over SSH the PC keeps the one count (MC there asks it first).
- `open_project` `sync: false` / `--no-initial-sync`: MC starts on the IBM i with only the spec files, so `sql`,
  `inventory` and `status` (`sync.wouldUpload`, `sync.notOurs`) can check the IBM i before the sources go up.
- `plan` lists `wouldReplace` (objects there that this project did not build); `build` `noOverwrite: true` (default
  with `--no-overwrite`) refuses them before anything runs. With `--push` and `--no-overwrite` the sync refuses to
  replace or delete files it did not upload. A target whose compile ran counts as built also when a hook after it failed.
- `run_command` runs read-only display commands (DSPFFD, DSPFD, DSPDBR, DSPPGMREF, ...) on `protectedLibs`, from
  QSYS, with their output to spool, an outfile in the current library, or QTEMP.
- `screen_open` returns the session's job (`number/user/name`, status); `screen_close` waits up to 15 s and says
  whether it ended.
- `inventory` (objects with creation time and owner, source members, an IFS folder) saved by name, and
  `clean` `since: <name>` deletes only what is new since it (`keep` for what stays), after a preview.
- `clean_remote` answers with `remains`: what is left in `~/mc`, MC processes, the current library, sign-ons.

## v0.3.37

- Over SSH (MC on the IBM i) the build job works in the project copy: a spec without a `CHGCURDIR` hook finds its
  relative stream files (`CPYFRMSTMF` for DDS and OPM sources looked in the user's home folder before).
- A source member MC creates is its own at once: when the copy into it fails, the next build replaces it without
  `replaceMembers`, and `clean` removes it.
- 5250 screens for byte-for-byte comparisons: `raw: true` on `screen`, `screen_open` and `screen_send` adds the
  records the IBM i sent since the last key (`hostWrites`, hex) and every field with its attribute byte, field format
  word and MDT (`allFields`, output-only fields too). `record: true` writes the session to
  `.mc/results/screen-<time>.jsonl` in tn5250-rs's recording format (hidden values masked).
- `download_file`: an IFS stream file to `.mc/results/` byte for byte; over SSH on the open connection.
- `sql` names every value it cut at 500 characters (`cutValues`).
- Docs: `debug_program` stops only at source statements, never before an OPM program's first one; the classic OPM
  debugger through the 5250 tools stops at MI instruction /0001 and shows named variables in hex (checked on PUB400).

## v0.3.36

- Fewer sign-ons: `plan` and `build` no longer start a command server job (`QZRCSRVS`) to load the user profile;
  only a build that migrates a source member reads it. `run_command` always runs in the build job.
- `clean_remote` stops MC and deletes its files over the session's SSH connection (no new sign-on while it is up),
  and refuses while a call is still running on the IBM i.
- `status` over SSH: `signOns` counts SSH and IBM i sign-ons over the server's whole life, across reconnects;
  while disconnected, `reconnectCost` says what the next call will cost.
- `MC_SSH_ALIVE_SECONDS` (default 60): how long the SSH connection may stay silent before it counts as lost.
- `whats_running` shows a running `run_command`, and `cancel` without a `buildId` stops one that hangs.
- `sql` names the columns past `maxColumns` (`omittedColumns`), and a `SYSTOOLS.SPOOLED_FILE_DATA` query that fails on
  its QTEMP work file points to the `spool` tool.
- Docs: what a build leaves in the current library (`EVFEVENT` and `OPTION: "*NOEVENTF"`, DDS source files, spooled
  files in `QPRTJOB`, `CRTBNDCL` listings through `OVRPRTF`).

## v0.3.35

- Duplicate sources: "two sources build X" is logged once per server (one line for all of them), and a build report
  names it only for objects that build compiled.
- `screen_open` applies the build job's library list (the spec's) after the sign-on: CHGLIBL on the first command line
  (`libraryList`, default true). `status` shows it as `libraryListCommand`; `--doctor` and the next steps say where the
  library list goes.
- `impact` lists binding directories apart (`bindingDirectories`), not among the dependents: the change does not need
  them rebuilt.
- A service program whose exports changed: the build report's `signatureChanges` lists its callers still bound to the
  old signature (they fail with MCH4431) and the rebind command for each (`UPDPGM ... MODULE(*NONE)`).

- Fewer sign-ons: a library-list change no longer closes and reopens the MCP server's read-only connection (it runs
  `CHGLIBL` on it), and the job monitor (`whats_running`, `cancel`, hook timeouts) reads through that connection
  instead of opening a third one. Measured on PUB400: each new JDBC connection is a sign-on.
- `status` shows `hostConnections`: every connection to the IBM i with its purpose, job, when it was opened and how
  often, and why; each open and reopen is logged. `--verbose` on the command line prints the count at the end.
- `--mcp --single-connection`: `sql`, `checkRows`, the monitor and `copy_rows` run on the build connection, so the
  server holds one connection. Queries run in a read-only transaction there; see docs/Cli.md for the trade-offs.

## v0.3.34

- A build that replaces a program or service program while a 5250 session is open says so in `screenSession` (also
  over SSH, where the session runs on the PC): a job keeps the copy it activated, so SIGNOFF, `screen_close` and
  `screen_open` (or RCLACTGRP for a named group) load the new one. The screens' `rebuiltServicePrograms` is now
  `rebuiltObjects` and includes programs.
- protectedLibs: the refusal names the exact file on the PC (also over SSH) and the line to add; `--doctor` shows
  whether the project sets it (`--project`, or the repository it runs in), and the next steps ask for it at setup.
- `impact` checks the library: `sourceOnly` lists targets whose object is not there (never built, or deleted),
  `presenceUnknown` SQL objects it cannot tell by name; `deployedOnly: true` leaves `sourceOnly` out. A failed check
  leaves the lists as before, with `presence` saying why.
- `clean` also removes the source members MC's builds created for the targets it cleans (the QDSPFSRC member of a
  display file, ...): `.mc/members.json` now records which target created a member. A member that was there before MC
  wrote it, that changed since, or that an earlier version recorded, is never removed; a member a lock kept is retried
  by the next `clean`. `clean` now deletes only in the current library: a target with a library of its own was
  checked there but deleted from `*CURLIB`, so another object of that name in the current library could go.

## v0.3.33

- `--mcp` (also `--mcp --ssh`) no longer needs `--project`: one server entry, registered once at user scope, serves
  every repository. MC uses the client's folder when it is a repository (`build.yaml`, `Rules.mk` or git; Claude
  Code's `CLAUDE_PROJECT_DIR` first; never the home folder). Started anywhere else, `status` says `no project` and the
  new `open_project` tool opens one (an absolute path, after cloning) or switches to another, without a restart.
- `--ssh-port` with `--mcp` or `--setup-vscode` implies `--ssh`; with other options it is no longer rejected.
- `--install-skills`: a skills folder that cannot be created or written is reported with its path and the reason, and
  the fallback (`--skills-dir <repository>/.claude/skills`); the other folders are still installed. Before, a
  `NoSuchFileException` stack trace.
- `--help`, `--doctor` and `--install-skills` end with "Next steps for your agent": the command that registers MC in
  Claude Code, Codex and OpenCode, and the Copilot setup, with this jar's path (and, from `--doctor`, the host, user,
  port or Code for IBM i connection) filled in; then restart the client (`/mcp` in Claude Code).
- `impact` takes a target as `plan` names it (`SRV_BASE36.MODULE`, `LIB/NAME`, the key) and a source or copybook file
  (`BASE36_H`, `qrpgleref/base36_h.rpgleinc`, `QRPGLEREF,BASE36_H`): the targets that compile it or copy it in and their
  dependents. Before, `NAME.TYPE` looked for an object named after the type.
- MCP `plan` / `build`: a source warning (e.g. two sources for one object) comes once while it lasts; later answers
  count it in `warningsShownEarlier`.
- `call_program` / `debug_program` after a build run in a new job (`newJob`), so they use rebuilt service programs
  instead of the copy the last call's job had activated. The 5250 screens carry `rebuiltServicePrograms` when a build
  rebuilt service programs while the session was open, with how to get a new job (SIGNOFF, `screen_close`,
  `screen_open`).

## v0.3.32

- `build` and `plan` with `files` (or `since`) now include a binder-less service program (`EXPORT(*ALL)`, `MODULE`
  in the spec) when its module changed, and so its binding directory and the programs that bind it: the same chain
  `impact` lists. Before, only service programs with a binder source were linked to their modules, and a changed
  module could leave a new export out of its service program.
- The dependency scan ignores comments, and reads table names only inside SQL statements (`EXEC SQL`, string literals,
  `FETCH`/`PREPARE`, cursors and CTE names left out); fixed-format F-specs need their file type column. On McOnSJLennon
  the objects listed as used but not built went from 125, mostly words from comments and free-form lines, to 17 real
  ones. Some build orders change where a comment made up a dependency.
- MCP build reports give `externalCount`; the list itself (`external`) comes with `showExternal: true`.
- Source members (DDS and OPM sources compile from one): MC records the members it writes in `.mc/members.json`
  (IBM i, library, file, member, change timestamps). An existing member that this project's builds did not write, or
  that changed since, is no longer replaced by an MCP `build`: the target fails with `failedAt: replaceMember`, `plan`
  warns first, and `replaceMembers: true` replaces them once the user agreed. The command line still replaces them
  with a warning. Before, the member text marked MC's members, so a member left by any earlier MC run was replaced
  without a word.
- `screen_open`: a Display Messages screen right after the sign-on is left with F3; its lines are in `skipped`.
- Docs: clone the repository before registering the MCP server (`--mcp --ssh` needs `--project`); the branch is
  `master`, links point at the release tag.

## v0.3.31

- `build` and `plan` take `targets`: exactly those targets (names, `NAME.TYPE` or the keys `impact` returns), like
  `--target` on the command line. Rebuilding a chain is `impact`'s targets plus dependents, with no fallback to the CLI.
- New MCP tool `clean_remote` (with `--mcp --ssh`): deletes this project's copy and MC's jar on the IBM i after a
  preview, stopping MC there first; the next tool uploads them again. `--clean-remote` now keeps the copy or the jar
  while an MC server still runs from it (deleting the jar under a running MCP server broke it until a restart).
- A build that replaces a source member MC did not create (DDS and OPM sources compile from a member) says so in the
  target's `warning`, and `plan` shows it first. MC marks the members it writes (member text), so a member written
  by an earlier MC version is reported once.
- `run_command` and `call_program` refusals for a spec without `protectedLibs` say which file gets the line. Over
  SSH, `run_command` uploads the changed spec first, so the added line counts at once.
- `call_program`'s preview flags programs with a display file (`displayFile`): in its batch job they stop at the
  open (`RNX1217`); use the 5250 tools.
- `status` has one `state`: `ready`, `starting` (over SSH) or `failed`. Over SSH `system` is the IBM i's host name,
  not `localhost`.
- Java without CA certificates (an empty or missing `cacerts`): `--doctor` prints `TLS CA store`, the MCP server
  logs it at start, `status` shows `tls`, and `screen_open` says what to install instead of `trustAnchors parameter
  must be non-empty`. A fixed store is read again at the next try.
- `--doctor` prints `SSH NOT USABLE` when only the host servers work (exit code still 0).
- SSH connections the server drops before the sign-on (PUB400's `Exceeded MaxStartups`, `connection is closed by
  foreign host`) are tried 4 times with a growing pause, then fail with a readable message.
- Build reports: severity-0 records (e.g. CPC5D0B "Service program created") move from `errors` to `messages`, and a
  message about the whole compile (e.g. RNS9308) is listed once.
- `call_program` returns the call's spooled output (`spool`), like `--call`. A call's host server job now keeps its
  printer output (`OVRPRTF SPLFOWN(*JOB)`): before, it went to the user's QPRTJOB job (as on PUB400) and neither showed
  it. The demo program `MCDHELLO` prints to QPRINT instead of `DSPLY` (nothing in a batch job), so a first call shows
  its lines.
- Docs: register the MCP server before starting the client (or reconnect with `/mcp`); restart it after fixing
  `cacerts`, changing the password source or deleting MC's files from a shell; interactive programs go through the
  5250 tools; the setup skill link points at the release tag.

## v0.3.30

- `--mcp --ssh`: a spec written on the PC (a scanned `build.yaml`, `mc-base.yaml` hooks) names the PC's folder in
  `CHGCURDIR`; MC on the IBM i now points it at the uploaded copy, as `--remote` already did. The first build no longer
  fails with the PC's path.
- `--mcp --ssh` survives a lost SSH connection: instead of stopping, the server answers the calls that were waiting
  with an error (their result is unknown) and the next tool that needs the IBM i connects again. It first stops the MC
  it left running there: only its own (a token in the process's command line), and if that MC cannot be stopped,
  nothing is synced and the next call tries again. A compile command that MC's job already started still finishes.
  The error says whether the link dropped or MC itself stopped on the IBM i. A start-up that failed (network, a stalled
  upload, Java on the IBM i) is also tried again by the next call instead of needing a restart. A rejected password is
  still never retried.
- `status` over SSH says `ibmi: connecting` or `disconnected` with the reason while MC is not running on the IBM i. The
  docs say that "connected" in `opencode mcp list` / `claude mcp list` only means the PC side is up.

## v0.3.29

- One jar name: the build writes `target/MasterCompiler.jar` and releases publish only `MasterCompiler.jar` (plus
  its `.sha256` and the Windows zip). `MasterCompiler-1.0-SNAPSHOT.jar` is no longer attached to new releases: a
  script that downloads it from `releases/latest/download/` must switch to `MasterCompiler.jar`.
- Releases carry GitHub build provenance attestations for the jar and the Windows zip:
  `gh attestation verify MasterCompiler.jar --repo kraudy/MasterCompiler --signer-workflow kraudy/MasterCompiler/.github/workflows/release.yml`.
- `--install-skills --skills-dir <dir>` installs the skills into that folder instead of the `--agent` ones under
  Java's `user.home` (which can differ from `$HOME`).
- `--setup-vscode` in a subfolder of a git repository no longer says "Not a git repository yet": it looks for `.git`
  in the parent folders too, and does not add `.mc/` to the folder's `.gitignore` when the repository's root
  `.gitignore` already ignores `.mc/` anywhere (and no `.gitignore` on the way has a `!` negation).
- Docs: `--help` and Cli.md say a build's `--dry-run` still signs on to the IBM i, and point to
  `--scan <dir> --generate-only -o build.yaml` to try MC with no IBM i; the README starts with a short quick start
  and has one "read the release, not master" note for agents instead of two.

## v0.3.28

- Java 8 works again for `--scan`, `--from-tobi`, `--diff` / `--since` and the MCP `build` / `impact` tools: since
  v0.1.1 they stopped with `NoSuchMethodError: List.of()` on Java 8 (the Java of PASE on many IBM i). The build now
  compiles against the Java 8 API (`release 8`), so a newer API fails the build instead of a user's run.
- No connection configured (no `--code4i`, no `IBMI_HOSTNAME` / `IBMI_USERNAME`): one line saying what to set,
  instead of a `NullPointerException: systemName` with its stack trace (and without asking for a password first).
  An unexpected error that reaches the command line's last catch prints one line too; `-x` adds its stack trace
  (build, MCP and compile errors keep their own output).
- MCP: the password and credential messages also tell terminal clients (Claude Code, Codex, Grok, OpenCode) what to
  set (`IBMI_PASSWORD_COMMAND` / `IBMI_PASSWORD_FILE`), not only VS Code's prompt.
- Releases publish `MasterCompiler.jar.sha256`: `sha256sum -c MasterCompiler.jar.sha256` next to the jar.
- Docs: the setup skill shows OpenCode's `mcp.servers` form, checks the jar's checksum and uses `--doctor` once the
  connection is set; Copilot.md names the tools that change things on the IBM i; examples call the jar
  `MasterCompiler.jar`; typo fixes.

## v0.3.27

- `--remote`: a `--project` folder that git ignores (or that is only untracked inside an enclosing
  repository) now uploads the files the folder has. Before, the enclosing repository's file list was
  used as-is, so a project with no git-known file uploaded 0 files and its spec was then "not found".
  The folder is walked only when git knows no file in it; a normal repository keeps its tracked and
  non-ignored files.
- Hooks: `Label: { Cmd: <CL command> }` is rejected when the spec is read, with the documented
  `- Cmd: <CL command>` form in the message. Before, the label became the command name and MC ran
  `LABEL CMD(...)` (in the run that found it, `CrtProgram:` turned into CRTPROGRAM).
- `--remote` build summary: a failed hook now shows the hook that failed (e.g. `CRTPROGRAM CMD(...)`)
  and its own joblog messages, ordered by severity, highest first. Informational messages (severity 00,
  e.g. RNF7031) are no longer printed or counted as compile errors, and the compile command of a target
  whose hook failed no longer hides the failure. The report's `failedCommand` names the failed hook.
- `--fetch` now prints the source file's last modification time (and its CCSID when the IFS reports
  one) in the `Fetched ...` line, so a stale file is visible without another tool.
- C targets (`CRTCMOD`, `CRTBNDC`) now default to `SYSIFCOPT(*IFS64IO)`. ILE C's own default is
  `*NOIFSIO`, so `fopen` / `open` on an IFS path failed at run time (CEE9901) even though the build
  succeeded. A project that needs the legacy behaviour sets `SYSIFCOPT: "*NOIFSIO"` in the target's
  `params:`.
- Docs: `--call` now says that a program ending in error inside the call's server job (QZRCSRVS,
  owned by QUSER) does not have its stderr or job-log line in the answer; write failure details to a
  stream file (read with `--fetch`) or to `QPRINT`.
- `--fetch` can be repeated to read several IFS files over one sign-on. With more than one path, `-o` must
  name a folder and the base names must differ. Each file prints its own `Fetched ...` line; a file that
  fails is reported and the rest continue (exit status 1 if any failed). One path behaves as before.
- `--download` now refuses `--sql`, `--fetch` and `--call` given beside it. Before, `--download` ran
  alone and the other options were silently dropped (and the `--sql` read-only check was skipped).

## v0.3.26

- Terminal agents (Claude Code, Codex CLI, Grok Build, OpenCode) are documented and supported next to Copilot in VS Code:
  [docs/Agents.md](./docs/Agents.md) and a new `mastercompiler-setup` skill (jar download, MCP entry per client, password
  from `IBMI_PASSWORD_COMMAND` / `IBMI_PASSWORD_FILE`, no VS Code needed). Nothing changes for Copilot.
- `--install-skills --agent copilot|claude|agents|all` (comma-separated): also installs the skills into `~/.claude/skills`
  and `~/.agents/skills` (Codex, Grok Build, OpenCode). Without `--agent` it installs into `~/.copilot/skills` as before.
  `--setup-vscode` installs the new skill into `.github/skills/` with the others.
- The password-rejected messages also say what to do outside VS Code (change the source the MCP entry reads, restart the server).

- `call_program` / `--call`: a `varchar` parameter, `{"type":"varchar","length":2000,"value":"..."}`, passes an RPG
  `VARCHAR` (2-byte length + text; `"prefix":4` for a 4-byte length), for a JSON text or any variable-length string.
  `length` is required (the declared size, in bytes). It is read back as the text the program left in it, trailing blanks
  included. `char` is unchanged (a fixed-length, blank-padded buffer).

## v0.3.25

Fixes and additions that came after the first v0.3.25 notes
- `--spec <file>` (with `--project`): build another YAML spec of the project instead of `build.yaml` (e.g. `--spec tobi.yaml`);
  it must be a file inside the project folder. Works over `--remote` and `--mcp --ssh` too.
- C targets accept `TERASPACE`, `DTAMDL` and `SYSIFCOPT` (`CRTCMOD`, `CRTBNDC`).
- A rebuild no longer fails with CPF5812 (member already exists): the source-member check does not need `SOURCE_TYPE`
  (the member `CPYFRMSTMF MBROPT(*REPLACE)` fills has none). For an explicitly qualified source file the existence checks
  look in that library only, not in any `QRPGSRC` on the library list (that made MC skip creating the target's file and
  the copy into it fail with CPFA0A9); `*LIBL` / `*CURLIB` keep the library-list lookup.
- `CRTSRVPGM` / `CRTPGM` `BNDSRVPGM`: a reference to a project service program built in `*CURLIB` gets the current library's name instead of `*CURLIB` (CPD0078).
- `--call`: a call that fails no longer crashes (NPE) reading back its parameters; they print as `(none: the call failed)`
  and the call's messages are shown.
- `debug_program`: variables are read as hex, up to 4096 bytes of each result. The helper is v5: on a confirmed debug run MC
  creates a missing helper or replaces one with a different version text; an existing v5 helper is reused.
  `call_program` / `debug_program` apply the YAML target params first, so the target's `SRCSTMF` is known when the
  program's source is checked.

Feedback from the ART200 runtime probes
- `--call LIB/PGM [--call-params '<json>'] [--libl ...] [--curlib ...]`: run a program from the command line in one job with
  that library list (no more `CHGLIBL` lost between `system` calls) and print its parameters, messages and the spooled
  output of its job (`QPRINT`, job log). `--remote --project <dir> --call ...` does it over SSH. `call_program`'s answer
  now names the `job` it ran in.
- C sources are targets: `NAME.module.c` (`CRTCMOD`) and `NAME.pgm.c` (`CRTBNDC`), compiled from the stream file with
  `DBGVIEW(*ALL)`; `NAME.srvpgm.c` is a module plus its service program. A `.c` file without the object type in its name is
  still ignored by the scan, so existing projects do not start compiling C they never had as targets.
- `--target NAME[,NAME.TYPE...]`: build only those targets of the spec (no dependents), to repeat one target after a one-line edit.

Feedback from the SETLL probe through `--call`
- `--call` reads only its job's own spooled files, never another job's: it waits (up to 15 s) until they are complete and have
  lines, and shows each one with its qualified job name and status. When the job owns none, it says so and lists the user's
  recent files by name only. (The earlier fall back to "files made since the call began" could serve a stale file.) A note
  warns that QPRINT is 132 characters wide.
- `--sql "SELECT ..."` (read-only, tab-separated rows, `--json`) and `--fetch /ifs/file [-o ...]` read what a probe wrote to a
  physical file or the IFS, so the spool is out of the loop.
- `--target` takes the spec's own form: `LIB/NAME`, `LIB.NAME.TYPE`, `LIB.NAME.TYPE.SOURCETYPE`; a name in several libraries is
  refused with the qualified names instead of building all of them.
- A `--call` that hangs says why: the job's status (`MSGW`), the last messages of its job log, and `--inqmsgry` answers
  inquiry messages with their default reply so the error shows in the job log.

Connection feedback from PUB400 (SSH on 2222, host servers blocked)
- `--doctor` / `--explain-connection`: where the connection comes from, host, user, SSH port, auth, libraries, and what SSH
  and the host servers do with it; never prints the password. `--ssh-port` > Code for IBM i's port > `IBMI_SSH_PORT` > 22.
- `--remote` / `--ssh-build --project <dir>`: build from the command line over SSH (upload MC and the project, run there,
  stream the output and exit code), no host servers needed.
- SSH copy: `.env`, `.env.*`, `.mc/`, keys and certificates are never uploaded (tracked by git or not); MC's folders on
  the IBM i and the copied files are private (700/600); only text files are tagged CCSID 1208; the jar is verified by
  SHA-256 and Java 8+ is checked there; `.mc/sync-manifest.json` catches same-size edits within the same second; two
  projects with the same folder name no longer share (and mirror over) one copy.
- Passwords: `--password-stdin`, `IBMI_PASSWORD_FILE` (refused unless only the owner can read it), a terminal prompt;
  `IBMI_PASSWORD` stays as before. Command-line builds go through the sign-on guard: a wrong password costs one attempt.
- SSH host keys: `--strict-host-key` / `IBMI_SSH_KNOWN_HOSTS` refuse unknown hosts with their fingerprint; keyboard-interactive
  sends the password to one password prompt and cancels on one-time-code prompts or several questions.
- Not done: TLS for the host servers connection.

Feedback from building DCL-PROC samples over SSH
- `--remote`: a `build.yaml` that names the PC's project folder in `CHGCURDIR` (the scan writes it) now runs in the uploaded
  copy (`--local-project`, set by `--remote`; also for folders below the project and for target hooks). `--push` rewrites
  target hooks too. The IBM i writes the build report, which comes back: `--json <file>` is allowed with `--remote`, and the
  output ends with a short summary (result, each failed target's command, its first compile errors). `--clean-remote` deletes
  the uploaded copy and MC's jar after a successful build.
- `--scan` warns about a program with `DCL-PROC main` and no `ctl-opt main(main)` (RNF7023) and about `DFTACTGRP` / `ACTGRP`
  in a `NOMAIN` module (the warnings are in the report too). `--srvpgm-from-exports`: a module that exports procedures
  and that no service program takes gets `NAME.SRVPGM` (`EXPORT(*ALL)`).
- `--download LIB/OBJ[,...] -o <dir>`: objects as save files over SSH (`SAVOBJ`, SFTP, then the temporary save file is deleted).
- Passwords: `--password-command` / `IBMI_PASSWORD_COMMAND` (a keyring or secrets manager) and `SSH_ASKPASS`.
  `--doctor` shows these sources, says why `SSH_ASKPASS` is not used, and lists what is missing when no connection is found.

## v0.3.24

- `debug_program` loads in GitHub Copilot: its `breakpoints` schema declares its items (a line number or
  `{line, module}`). Copilot refused the tool with "tool parameters array type must have items". After updating, run
  Developer: Reload Window in VS Code: restarting only the MCP server keeps Copilot's old schema.

## v0.3.23

- `debug_program`: run a program like `call_program` with breakpoints on source lines; at each stop MC reads the
  variables you name (data structures subfield by subfield) and the program goes on by itself. The answer lists every
  stop with its line, hit and values. Same preview and refusals as `call_program`; a breakpoint inside a loop stops at
  most `maxHits` times. The first run creates MC's helper program MCDBG (C, IBM i source debugger APIs) in the current
  library; refused when that library is in `protectedLibs`. A call that times out loses its stops.

## v0.3.22

From a team's feedback on deploying and testing with MC
- `run_command`: one CL command (SBMJOB, ENDJOB, ...) in MC's job with a preview and `confirm`; refused when it names
  a `protectedLibs` library or the spec has none; logged in `.mc/commands.log`. No more programs written only to run a command.
- `call_program`'s preview lists `otherEffects`: what the source names besides database writes (SBMJOB, ENDJOB, QSH,
  QCMDEXC, CALL, IFS commands, ...), and says those are not checked. An empty `writes` no longer reads as harmless.
- `upload_file` also takes files from the spec's `uploadSources` (folders on the PC besides the project); the preview
  shows the local path. `status` shows `uploadFolders`, `uploadSources` and `screenCcsid`.
- 5250 screens use the system's CCSID (QCHRID's code page) unless `ccsid` or `MC_5250_CCSID` says otherwise: accents
  show right on a non-37 system.
- Smaller reports: `plan` and `build` only count unchanged (skipped) targets (`skippedNote`); `showSkipped: true` lists
  them. A plan shows each hook's `timeout`.
- Targets taken out of the spec: MC records the objects it builds (`.mc/built-objects.json`); `plan` and `build` list the
  ones no target has any more in `formerTargets`, and `clean formerTargets: true` deletes them (with its preview).
- `sql`: a column that does not exist (SQL0206) comes back with the columns of the query's tables.
- 5250 hidden fields (a PASSCODE, a two-factor token, a password on a later screen): MC asks the user for the value
  in a password box and types it; the value never goes through the chat or the agent and is never logged or
  returned. `screen_send` takes `ask: [field numbers]`; a hidden field besides the password on the sign-on display
  is asked before Enter (an empty one is not a refused sign-on). The box is an MCP URL elicitation (a one-time page
  on 127.0.0.1) when the client offers it, else a dialog of MC's own. The Windows zip's Java adds `jdk.httpserver`.

## v0.3.21

From a team's feedback on long builds
- `build` no longer keeps the agent waiting: it waits up to `wait` seconds (20) and, if the build is still running,
  returns a `buildId` with the stage, target, command and seconds so far. `build_status` follows it (or returns the
  report once it ends). Tool calls run on threads of their own: `build_status`, `whats_running` and `cancel` are
  never queued behind a build; other tools that use the build job are refused while it runs (reads on a
  read-only connection still answer).
- `whats_running`: the build job seen from another connection: its status (RUN, MSGW, LCKW, DEQW, ...), call stack,
  the locks it waits for and the jobs holding them, the message it waits on and its last joblog lines.
- Hook `timeout: <seconds>` (and the spec's `hookTimeout`): past it, the job is looked at (the report's `timeouts`)
  and stopped (cancel, then ENDJOB *IMMED if needed); the target fails with `failedAt: timeout`.
- Inquiry messages in the build job get their default reply (`inquiryReply: "*DFT"`, CHGJOB INQMSGRPY), so a
  hook fails instead of waiting in MSGW. `*SYSRPYL` and `*RQD` can be chosen.
- `cancel`: with a preview and `confirm`, stops the running build on the IBM i (cancel, then ENDJOB *IMMED);
  nothing more of it runs. Stopping the call in VS Code did not stop the job.
- `screen_open` over TLS trusts the Windows trusted roots on Windows (the Windows zip's Java now has
  `jdk.crypto.mscapi`) and `MC_TRUSTSTORE` (a CA certificate or a key store).
- Agent instructions: say what a long call runs and how long it may take, report while a build runs, and say
  when something does not respond.
- Fixed: a `Cmd:` hook (or a command MC does not model) with a quoted value, e.g. `SNDMSG MSG('...')`, failed with
  SQL0104: its quotes are now doubled for QCMDEXC.

## v0.3.20

From a team's feedback on testing with MC
- RPGUnit results as JSON in the build report: each `RUCALLTST` hook gives a `tests` entry with the counts and,
  per failing test, its message, statement and the expected and actual values. MC asks RUCALLTST for its XML (a temporary file it removes) unless
  the hook names one; with an RPGUnit too old for `XMLSTMF`, the counts from its completion message.
- Compile errors apart from hook messages: `errors` and `joblog` are the compile's own; what hooks send (a test
  run's runtime messages) is in `hookJoblog`. `failedAt` says what failed: `compile`, `hook`, `tests` or
  `protectedLibs`.
- `protectedLibs` and hooks: the check runs after the target's `before` hooks (files they create are resolved
  again). A plan runs no hook: a write that resolves to a protected library now, with a hook naming the file,
  is reported instead of refused and checked again by the build. A refusal names the hook.
- `upload_file`: a project file to an IFS folder the spec allows (`uploadFolders`), with a preview (size,
  SHA-256, what it replaces) and `confirm`. Text files are tagged UTF-8. Logged in `.mc/uploads.log`.
- `call_program` `checkRows`: queries run before and after the call; the answer lists the rows inserted,
  deleted and changed, column by column.
- `spool`: list and read the user's own spooled files.
- Fixed: with `--push` and a scanned project (only `mc-base.yaml`), the job changed to the folder on the PC
  (CPFA0A9) instead of the pushed copy.

## v0.3.19

Agent instructions, second pass of the review
- Quick checks and the demo follow the first-build rule (`status` and `plan` with the user); `call_program` with
  its preview and `confirm`.
- `protectedLibs` described as it works: a build creates objects in the current library and fails a target that can
  change a file in a protected library; `call_program` and `copy_rows` refuse those libraries.
- `sql` limits with and without `format` in the skill and in `maxColumns`.
- Setup guide: the "own Java" block is not run after the Windows zip (it would reset `$java` / `$jar`);
  `docs/Copilot.md` sets both; the read-only password prompt template has the Reset Cached Inputs note.
- The "no credentials" error no longer suggests a `.env`; `docs/Cli.md` states the SSH key rule.

## v0.3.18

Agent instructions, from a review of what agents read
- In VS Code, MC's tools only: never a `.env`, the jar in a terminal, or the password in the chat. Queries go
  through `sql`, not the Db2 for IBM i extension (it signs on outside MC's guard).
- Before the first `build` of a session, `status` and `plan` with the user; tools that write only with `confirm`
  after the user agreed (also in the server's own instructions).
- After an authentication error no tool on that connection, `plan` included: ask, then the re-enter steps.
- Setup guide: `$java` / `$jar` set once (the Windows zip's paths), stop the server before replacing MC, the SSH
  key rule (with a password typed, keys in `~/.ssh` are not tried), the manual template's password prompt text.
- `maskColumns` and personal data: never another way around the mask; replace in `set` before `confirm`.
- 5250 only for display files; `sql` limits with and without `format`; `keepGoing` differs from the command line.
- `docs/Copilot.md` matches the guide (the zip, SSH by default, `import_source` instead of `--import`).

## v0.3.17

- `sql` `format: "inserts"`: columns Db2 generates in the query's table (`HAS_DEFAULT` in `QSYS2.SYSCOLUMNS2`:
  identity, row change timestamp, ROWID, row begin / end, transaction start id, generated expressions) are left out,
  so the statements insert; the file and the answer list them (`omittedGenerated`). `generated: "keep"` keeps
  identity values with `OVERRIDING SYSTEM VALUE`. GENERATED BY DEFAULT columns keep their values.

Fixes from a review
- Sign-on: attempts for one host and user run one at a time, so a 5250 `screen_open` (or a read-only connection to
  the same profile) during the SSH start-up cannot send the same wrong password alongside it.
- `SSH_MSG_DISCONNECT: 2` counts as a rejected password only when it is about authentication (code 2 is also a
  protocol error); a failed sign-on with no password (key only) is not recorded as one.
- 5250 sign-on: the sign-on display again (a hidden field where the password was, or the user field in its place and a
  hidden field anywhere) means refused; another display, even with a hidden field of its own, means signed on. The IBM i
  ending the session right after the password counts as a refusal.
- `sql`: before a query runs, Db2's own parse of it (`QSYS2.PARSE_STATEMENT`) must show no table it would change and,
  on a read-only connection, nothing outside its libraries and the catalogs (comments and quoted names no longer slip
  past the text check); `FINAL` / `NEW` / `OLD TABLE (` is refused; each `set` value must be one expression (no
  comments, no `;`, balanced parentheses), also `copy_rows`' `set` and `where`; `table` must be a table name. The
  text check sees through comments and quoted names; on a read-only connection a query Db2 cannot parse does not run.

## v0.3.16

Query results to a file
- `sql` with `format`: `csv`, `json`, `md` or `inserts` writes the whole result to `.mc/results/<file>` on the PC
  (every column, exact values, up to 10000 rows; a read-only connection's `maxRows` still caps it). The chat gets
  the file, the counts and the first rows. Also over SSH and on read-only connections.
- CSV: every value quoted, `"` doubled, NULL empty, UTF-8 with a BOM so Excel reads it. JSON: objects by column
  name, values as text (exact), a repeated name gets `_2`. Markdown: a table.
- `inserts`: INSERT statements for `table` (default: the query's only FROM table, unqualified) with typed
  literals: numbers exact, `DATE` / `TIME` / `TIMESTAMP '...'`, `X'...'` for binary, `'` doubled; 100 rows per
  statement. Made for RPGUnit setUp.
- `set` replaces columns on the system read (SQL expressions over the row), so replaced values never leave it;
  for `inserts` on a read-only connection, its `maskColumns` must be replaced.

## v0.3.15

- Windows download with its own Java: `MasterCompiler-windows-x64.zip` holds `MasterCompiler.jar` and a trimmed
  Java 21 runtime (`runtime\`), so nothing else is installed. Setup uses that runtime when it is next to the jar.
  The setup guide downloads it on 64-bit Windows; the plain jar stays for other systems and your own Java.
- Moving an existing setup to the zip: point the `mastercompiler` entry in `mcp.json` at
  `tools\MasterCompiler\runtime\bin\java.exe` and `tools\MasterCompiler\MasterCompiler.jar`.

## v0.3.14

5250 sessions (green screens)
- `screen_open`, `screen`, `screen_send`, `screen_close`: an interactive 5250 session on the build system from the
  PC, over TLS (port 992), MC's own client (no emulator needed). The agent reads the screen (lines, cursor, input
  fields with their labels), types into fields and presses Enter, F1-F24, PageUp / PageDown and so on.
- Sign-on: one attempt with the build connection's password, through the sign-on guard; a refused sign-on blocks
  this user's builds too (same profile). Preview first, then `confirm`.
- Hidden (password) fields are never shown and never typed into.
- Each screen is written to `.mc/screen.txt`, which you can keep open in VS Code to watch.

## v0.3.13

- A rejected password's error tells the agent to ask the user whether to type it again and lists the steps:
  "MCP: Reset Cached Inputs", "MCP: List Servers" > mastercompiler > "Restart Server", type it in VS Code's
  prompt (never in the chat). Same steps in both skills.

## v0.3.12

- Setup guide: "Update, reinstall, or re-enter the passwords": stop the server before replacing the jar
  (Windows keeps it open), when `--setup-vscode` helps, "MCP: Reset Cached Inputs" to type the passwords again.

## v0.3.11

Sign-on safety (a wrong password never disables the profile)
- Each sign-on is one attempt: over SSH the password goes once (no retry, not to both `password` and
  `keyboard-interactive`), and keys from `~/.ssh` are not offered when a password is given and the connection
  has no key of its own.
- After IBM i rejects a password (`CPF22E2`, `CPF2204`, `CPF22E5`, SSH `Auth fail`, ...) MC does not sign on
  to that host and user again in that run: every tool answers with the reason, and the server stays up.
- `.mc/auth-blocked.json` keeps the rejection (no password, only a salted hash): a restart with the same
  cached password does not sign on; another password gets one attempt; a successful sign-on clears it. A
  disabled profile or expired password (`CPF22E3` / `CPF22E4`) gets no attempt until the file is removed.
- `status` answers without a connection and lists every connection (build and read-only) with its state.
- `--setup-vscode` password prompts say to run "MCP: Reset Cached Inputs" after a password change.

## v0.3.10

- `copy_rows`, data from one system to another without `seeds.yaml`: rows of a table on a read-only connection
  inserted into the current library with their exact values; `set` replaces columns there (masked columns must be
  replaced), `deleteWhere` clears the target rows first, more than `maxRows` fails, preview then `confirm`,
  confirmed copies logged in `.mc/copies.log`.
- `maskColumns` also apply to `copy_rows`: those columns must be replaced in `set`.

## v0.3.9

Removed
- The `seed` tool and `seeds.yaml`: test data belongs in the tests; the skill shows an RPGUnit test inserting its rows
  with SQL in setUp and removing them in tearDown.

Read-only connections
- `connections:` in the spec: `build` (tools refuse to run on another connection) and `readOnly` systems with the
  only `libraries` read there, `maxRows` and `maskColumns`.
- `sql`, `find_object`, `find_source` take `connection` to read a read-only system; a read-only MC runs there (over
  SSH, or in process over the host servers) with a read-only JDBC connection and no tool that writes.
- `compare`: one object on the build system and a read-only one side by side (create timestamps, per module the
  source member, recorded source change and module create timestamps), with the differences.
- `maskColumns`: `sql` shows those values masked.
- Each read-only connection's password comes from its own VS Code prompt (`IBMI_PASSWORD_<NAME>`); `--setup-vscode`
  adds the prompts, also to an existing `mcp.json`.

## v0.3.8

Tools
- `sql`: one read-only `SELECT` / `VALUES` / `WITH` per call (the driver opens the connection read only), with the
  spec's library list, row and column limits and a timeout.
- `find_object`: the libraries holding an object, the one the library list resolves to, and your authority to each.
- `find_export`: who exports a symbol (service programs on the library list, binding directories listing them,
  project sources), or everything one service program exports.
- `seed`: replays the project's `seeds.yaml` (copy rows with overrides, or one row) into the current library or
  `seedLibs` only, never into a `protectedLibs` library; preview first, then `confirm`.
- `call_program`: runs a program the project builds into the current library with typed parameters (char, packed,
  zoned, int) in its own job with the spec's library list and a time limit; refused when its source can write to a
  protected library; preview first, then `confirm`.
- `status`: version, IBM i user, current library and library list, project, spec, `protectedLibs`, SSH stage.
- `find_source`: bound service programs, binding directory entries, and where an object not on the library list is
  (or that you lack authority to it).

Spec and safety
- `protectedLibs`: each RPG / COBOL target lists the database files it can change and where they resolve; a write
  into a protected library fails the target before it compiles.
- `curlib:` / `libl:` keys; `mc-base.yaml` may hold only globals.
- Hooks: any CL command (`Cmd:` or unknown names, run as written), per-hook `ignore: [CPFxxxx]` like MONMSG.
- `recreate: true` for binding directories.
- CHGLIBL / CHGCURLIB hooks also run in `plan` and before the other tools, so they see the spec's library list.
- `BNDDIR` references default to `*LIBL` (only CRTBNDDIR creates in `*CURLIB`); a `BNDDIR` param orders the build;
  for SQLRPGLE it goes into `COMPILEOPT`.
- YAML errors give the line and column.

Reports
- Summary per target first; messages from severity 20 (`minSeverity`); duplicates removed; joblog severity 30+ in
  `errors`, severity 20+ promoted when a failed target has no compile error; CPD5D02 symbols listed per target,
  CPD5D1D as binder warnings, CPD5D09 dropped.
- `hooks` (every hook command and how it ended), `spec` (spec files and hash), `currentLibrary` / `libraryList`
  after the hooks, per target `writes` and `bindingDirectories` (where each resolves), `warnings` (two sources
  building one object). A failed global hook is reported with its command and messages.

Sync and import
- Full syncs remove files the project no longer has from MC's own folder on the IBM i; a changed spec is always
  uploaded, and targets defined only in it are rebuilt.
- Copy directives with column 1-6 markers (`D/COPY`, change markers), national characters; `NOMAIN` members import as
  `.module.*`, comment-only members as documentation, TXT copybooks as `.include.rpgle`; `refresh` for files already
  in the project; one note per kind instead of one per file.
- Setup adds `.mc/` to `.gitignore` and suggests `git init`; `--next-file` is removed once saved.

## v0.3.7
- `import_source`: a missing member is reported in `notImported` and the rest is still imported; each file's path;
  kept files downloaded to the PC; objects built from members looked for across the library list; copybook count;
  `dryRun`.

## v0.3.6
- SSH start-up logged stage by stage, upload progress, stalled transfers stopped with how far they got
  (`MC_STALL_SECONDS`), uploads size-checked before use, a broken jar on the IBM i uploaded again, hung remote commands
  time out (`MC_REMOTE_TIMEOUT`), a dead connection ends with a clear message.

## v0.3.5
- SSH start creates the project folder on the IBM i (empty repositories); `--next-file`; the connection is saved in the
  handover prompt; the setup guide is read at the release tag.

## v0.3.4
- Window handover: `--setup-vscode --next` saves the pending request as `/mastercompiler-continue`.
- Java: bitness read from the executable, stable installations preferred over the Java extension's folder.

## v0.3.3
- `-h` / `--help`, plain usage and setup preview; setup warns on `Q*` current libraries and picks the best Java.
- The IBM i password is typed only in VS Code's MCP prompt.

## v0.3.2
- `find_source` and `import_source`; the build report's `external` list; MCP logs show the commands MC runs.

## v0.3.1
- SSH answers `initialize` at once; many files go as one tar; `clean` lists first and deletes only with `confirm`;
  SQL tables are never dropped; existing binding directories are kept.

## v0.3.0
- Copilot + Code for IBM i: `--code4i`, `--setup-vscode`, MCP over SSH, the small `MCD*` demo, TOBi / Bob conversion.
