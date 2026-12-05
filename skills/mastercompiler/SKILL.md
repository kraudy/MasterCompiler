---
name: mastercompiler
description: >-
  Build IBM i objects with MasterCompiler (MC): YAML build specs, --scan to
  generate a dependency-ordered spec, --dry-run plans, --diff incremental
  builds, and --json build reports with file/line compile errors for an
  edit-compile-fix loop; and work with an IBM i through MC's MCP tools: Db2
  queries, CL commands in MC's job, IFS files, members and save files between
  the PC and the IBM i, program calls and debugging, test rows from another
  IBM i, 5250 screens, and --rpc --batch scripts. Use when compiling
  RPG/SQLRPGLE/CL/DDS/SQL/BND sources on IBM i, writing or fixing an MC spec,
  reading an MC report, using MC's tools, or before proposing a new MC
  feature. Triggers: MasterCompiler, MC, build spec, tobi.yaml, mc-base.yaml,
  CRTBNDRPG, CRTRPGMOD, CRTSRVPGM, EVFEVENT, compile errors, RNF, incremental
  build, MC capabilities, MC tool, run_command, download_object, call_program.
---

# MasterCompiler (MC)

MC compiles IBM i objects from a YAML spec, in the order the spec lists them. It
runs the real IBM i compilers (CRT* commands through `QCMDEXC`), so a green MC
build is a real build. For shell access to the IBM i itself see the
`ibm-i-pase` skill in this repo.

<!-- capabilities:start: generated from src/main/resources/capabilities.yaml -->
## What MC already does

Before proposing a new MC feature or scripting around MC, look here or call the `capabilities` tool with the
need in plain words (it needs no connection, also `--tool capabilities --args-json '{"need":"..."}'`):
it answers with the tool, its arguments, an example and whether MC covers the need fully, partly or not.

| Area | Need | How |
|---|---|---|
| Build | compile what changed and its dependents | `build` (since, files, targets, wait); CLI `--project . --since HEAD --json report.json` |
| Build | compile errors at file:line:column, also in copybooks | `build` (minSeverity); CLI `--json report.json` |
| Build | what would compile, in order, with which commands | `plan` (since, files, targets); CLI `--dry-run` |
| Build | what depends on an object or copybook | `impact` (object, deployedOnly) |
| Build | rebuild only the dependents already in the library | `build` (files, since, deployedOnly); `plan`; `impact`; CLI `--project . --since HEAD --deployed-only` |
| Build | follow a long build; what the job does; stop it | `build_status` (buildId, wait); `whats_running`; `cancel` |
| Build | RPGUnit tests on every build, results as JSON | `build`; spec `after hook of the test target: Cmd: RUCALLTST TSTPGM(*CURLIB/TESTPGM1)` |
| Build | CL before or after a target or the build, with MONMSG-like ignore | `build` (globalHooks); spec `before / after / success / failure: - Cmd: DLTF FILE(*CURLIB/WORK)  ignore: [CPF2105]  timeout: 300` |
| Build | keep MC's programs and tools off production libraries | CLI `--protected-libs PRODLIB (or MC_PROTECTED_LIBS)`; spec `protectedLibs: [PRODLIB]` |
| Build | build or plan into another library, with another library list (curlib, libl) | `build` (curlib, libl); `plan`; `status`; CLI `--curlib TESTLIB --libl APPLIB`; spec `before: - Cmd: CHGCURLIB CURLIB(TESTLIB)` |
| Build | refuse to replace objects this project did not build | `build` (noOverwrite); CLI `--no-overwrite` |
| Build | build over SSH from a laptop or CI | CLI `--remote --project . (or --push /home/USER1/repo)` |
| Build | delete this project's objects (a preview first) | `clean` (confirm, formerTargets) |
| Build | what a session added, then delete only that | `inventory` (library, ifs, save, since, format, dest); `clean`; `clean_remote` |
| Build | a library's objects or members, or a folder's files, into a csv / json / md file | `inventory` (library, ifs, lists, columns, format, dest); `sql` |
| Build | check a cleanup, list an IFS folder | `inventory` (since, library, ifs, offset, limit); `clean_remote` |
| Build | end a trial, delete MC's own files on the IBM i | `clean_remote` (since, keep, confirm); `inventory`; `clean`; CLI `--clean-remote --remote` |
| Build | whole libraries side by side | `inventory` (library); `compare`; `sql`. Partly: No library-to-library diff in one call: inventory lists one library of the build system at a time, sql reads a read-only connection's OBJECT_STATISTICS, and compare checks one object on both systems. |
| Sources and specs | generate a dependency-ordered spec from the sources | CLI `--scan . --generate-only -o build.yaml` |
| Sources and specs | convert a TOBi / Bob project | CLI `--from-tobi .` |
| Sources and specs | bring source members from the IBM i into the repository | `import_source` (objects, members, into, dest, flat); CLI `--import LIB/SRCPF -o repo` |
| Sources and specs | where an object was compiled from | `find_source` (objects, connection) |
| Sources and specs | edit source members on the IBM i in place | not in MC: Sources live in the repository; import_source brings members there. DDS and OPM targets compile from a member MC writes from the repository (build's replaceMembers). |
| Db2 and objects | read-only Db2 query; the whole result as csv, json, md or inserts | `sql` (statement, format, dest, bom, maxRows, set, connection); CLI `--sql "VALUES 1"` |
| Db2 and objects | which library holds an object, and authority to it | `find_object` (name, type) |
| Db2 and objects | who exports a procedure (binder errors) | `find_export` (symbol, serviceProgram) |
| Db2 and objects | what a program is bound to; who resolves each import | `find_export` (program, symbols). Partly: The catalog views MC reads have the bound modules and service programs and their exports, not a program's import list: give the imports in symbols (from the binder listing or the prototypes it calls) and each comes back with the bound service program that exports it. A service program bound as *LIBL is found as *LIBL finds it, the system part (QSYS's runtime service programs) first. |
| Db2 and objects | the same object here and on another system | `compare` (object, connection) |
| Db2 and objects | an object's timestamps on a read-only server, for compare | `object_info` (object) |
| Db2 and objects | a table's rows, typed, from a read-only server for copy_rows | `export_rows` (from) |
| Files | read an IFS text file, its first lines or its tail | `ifs_read` (path, startLine, maxLines, tail) |
| Files | list an IFS folder with size, CCSID, mode and owner | `ifs_list` (path, limit); `inventory` |
| Files | an IFS file or a source member to this PC | `download_file` (path, member, toCcsid, dest); CLI `--fetch /home/USER1/file -o out/` |
| Files | objects in a save file, to this PC | `download_object` (object, objects, eachObject, type, dataCompression, dest); CLI `--download MYLIB/ORD100 -o out` |
| Files | a file or an archive to an IFS folder | `upload_file` (file, to, extract, clean, eol, confirm); spec `uploadFolders: [/home/USER1/app] (where on the IBM i); uploadSources: [/path/on/pc] (folders outside the project files may come from)` |
| Files | restore a save file on the IBM i | `upload_file`; `run_command`. Partly: In steps: upload_file the .savf into an uploadFolders folder, then run_command CPYFRMSTMF into a save file and RSTOBJ (not into a protectedLibs library). |
| Commands and programs | one CL command in MC's job, MONMSG-like ignoreErrors | `run_command` (command, pase, timeout, wait, ignoreErrors, confirm) |
| Commands and programs | run a PASE shell command over SSH with file send/get (CI, linking) | CLI `--pase 'cmd' --send file --get output -o dist/ --timeout 900 --ssh-key ~/.ssh/ibmi_ed25519` |
| Commands and programs | run a program with parameters; rows it changed | `call_program` (program, parameters, checkRows, confirm); CLI `--call LIB/PGM --call-params '[...]'` |
| Commands and programs | stop at source lines and read variables | `debug_program` (program, breakpoints, variables) |
| Commands and programs | spooled files (listings, RPGUNIT, QPJOBLOG) | `spool` (file, job, list) |
| Commands and programs | the server job's recent messages | `joblog` |
| Test data and other systems | read another IBM i (production) read only | `sql` (connection); CLI `--mcp --read-only --libl PRODLIB`; spec `connections.readOnly` |
| Test data and other systems | real rows from another system into the development library | `copy_rows` (connection, from, where, set, to, confirm) |
| Test data and other systems | rows as INSERT statements for a test's setUp | `sql` (format, set, table) |
| 5250 screens | a green-screen session to run and check display programs | `screen_open` (confirm, record); `screen`; `screen_send`; `screen_close` |
| Server and scripts | version, user, libraries, connections and sign-ons; the spec in use | `status`; `plan` |
| Server and scripts | open or switch the repository | `open_project` (path, sync) |
| Server and scripts | scripts and pipelines over one connection, exit codes | CLI `--rpc --batch --script steps.ndjson (--tool NAME --args-json '{...}', --confirm, --fail-fast, --socket)` |
| Server and scripts | fewer sign-ons; a limit on them | CLI `--single-connection --max-sign-ons 4` |
| Server and scripts | explain and test the connection | CLI `--doctor` |
| Server and scripts | set up or use an explicit SSH private key (CI, no password) | CLI `--setup-ssh-key (--ssh-key ~/.ssh/mc_ibmi_ed25519)` |
| Server and scripts | set up a client (VS Code, Claude Code, Codex) and skills | CLI `--setup-vscode --project . (or --install-skills --agent claude)` |
| Server and scripts | promote or deploy into a production library | not in MC: No promote tool: MC never writes into a protectedLibs library. To rebuild the same targets into another library: plan, then build, with curlib (and libl) for that call (other-library). To move the objects as built: download_object, then upload_file and RSTOBJ (restore-object); otherwise the shop's change management tool. |
<!-- capabilities:end -->

## Where MC runs

| Mode | How it connects | Needs |
|------|-----------------|-------|
| **On the IBM i** (PASE, over SSH) | Current job's user profile | Java 8+ in PASE; no credentials file |
| **Remote** (laptop, CI, container) | JT400 host servers, or SSH with `--remote` / `--mcp --ssh` | Host servers: `.env` with `IBMI_HOSTNAME`, `IBMI_USERNAME`, `IBMI_PASSWORD` in the working directory. SSH: `IBMI_HOSTNAME`, `IBMI_USERNAME` and a password source (`IBMI_PASSWORD_FILE` / `IBMI_PASSWORD_COMMAND`), or an SSH key |
| **Offline** (`--generate-only`) | none | Nothing; scan and spec writing only |

**With the `mastercompiler` MCP server registered (Copilot in VS Code, or Claude Code, Codex, Grok, OpenCode), use
its tools** (`build`, `plan`, `sql`, ...): the server already has the password (from VS Code's prompt, or from the
`IBMI_PASSWORD_COMMAND` / `IBMI_PASSWORD_FILE` its entry names). Do not run the jar from a terminal for that
work, never create a `.env`, and never ask for the password in the chat, a terminal or a file. A `.env`
is something a person sets up for command-line or CI use. **Without the server**, a terminal agent may run the jar
below, with the password from `IBMI_PASSWORD_FILE` / `IBMI_PASSWORD_COMMAND` (or `--password-stdin` from a pipe),
never typed to you; an authentication failure is not a reason to switch from the tools to the jar. To register the
server for a terminal agent, follow the `mastercompiler-setup` skill.

Get the jar from the latest release,
`https://github.com/kraudy/MasterCompiler/releases/latest/download/MasterCompiler.jar`
(`curl -LO` works in PASE too), or build it with `./mvnw clean package`
(`target/MasterCompiler.jar`). The examples below call it `MC.jar`.
To update or reinstall MC in VS Code, or have the user re-enter its passwords, follow "Update,
reinstall, or re-enter the passwords" in the `mastercompiler-vscode` skill (terminal agents: `mastercompiler-setup`).
Running on the IBM i is the simplest agent path: copy the jar next to the sources and
run it over SSH. No password ever lands in a file.

## Target keys

A target is `library.object.objecttype.sourcetype`, e.g. `curlib.HELLO.pgm.rpgle`.
Object type + source type pick the command (`pgm.rpgle` → `CRTBNDRPG`,
`module.rpgle` → `CRTRPGMOD`, `srvpgm.bnd` → `CRTSRVPGM`, `pf.dds` → `CRTPF`,
`table.sql` → `RUNSQLSTM`, ...). `curlib` resolves to the job's current library.

## Spec shape

```yaml
defaults:            # params applied to every target (MC default: OPTION(*EVENTF))
  DBGVIEW: ALL
  OPTION: EVENTF
before:              # global CL before any target
  ChgCurDir:
    DIR: /home/USER/myrepo   # makes relative SRCSTMF paths resolve
targets:             # compiled in this order: dependencies first
  curlib.ART300.module.rpgle:
    params:
      SRCSTMF: QRPGLESRC/ART300.module.rpgle
  curlib.FARTICLE.srvpgm.bnd:
    params:
      SRCSTMF: QSRVSRC/FARTICLE.srvpgm.BND
      MODULE: [ART300]
  curlib.ART201.pgm.rpgle:
    before:          # per-target hooks: before / after / success / failure
      AddBndDirE: { BndDir: SAMPLE, Obj: FARTICLE }
    params:
      SRCSTMF: QRPGLESRC/ART201.pgm.rpgle
```

- **Relative `SRCSTMF` resolves against the IBM i job's current directory**, not the
  shell's. A hand-written spec with relative paths needs a global `ChgCurDir` to the
  source root in `before:`. `--scan` adds it for you.
- Params are CL keywords; values are flexible (`no`, `*NO`, `NO` all work).
- A full CRT* command can be pasted as `command:`; `params:` still wins.

### Hooks, protected libraries, binding directories

```yaml
curlib: DEVLIB                 # library settings for the build job (CHGLIBL / CHGCURLIB before any hook);
libl: [DEVLIB, LIB1]         # also allowed alone in mc-base.yaml for scanned projects
protectedLibs: [LIB4]       # a program that can write to a file resolving here fails before compiling
uploadFolders: [/home/USER1/app]  # IFS folders upload_file may write to (none: upload_file is refused)
uploadSources: [../app/target]    # folders on the PC it may also take files from, besides the project
ignoreMessages: [CPF9898]    # message ids left out of every joblog MC reports (another program's, e.g. an exit program's)
hookTimeout: 600             # seconds any hook may run (default: no limit); a hook's own timeout wins
inquiryReply: "*DFT"         # default: inquiry messages get their default reply, so a hook fails instead of waiting
before:
  - ChgLibl: { LibL: "DEVLIB LIB1" }       # also applied by plan, find_source, sql, ...
  - Cmd: CPYOBJS FROMLIB(LIB1) TOLIB(DEVLIB)   # any CL command, run as written (quotes as in CL: MC doubles them)
    ignore: [CPF2105]                        # like MONMSG: these messages do not fail the hook
  - DltObj: { Obj: "*CURLIB/WORK", ObjType: "*FILE" }
    ignore: [CPF2105]
  - Cmd: CALL PGM(LIB1/PGM1)
    timeout: 300               # past 300 s: its job is looked at (timeouts), then stopped; the target fails
targets:
  curlib.APPDIR.bnddir.bnddir:
    recreate: true               # delete and create it: only the spec's ADDBNDDIRE entries remain
```

- A **binding directory target** (`curlib.NAME.bnddir.bnddir`) is created once and then kept between
  builds; its `ADDBNDDIRE` hooks run on every build (an entry already there is not an error).
  Entries for project modules and service programs are qualified with the current library's name;
  other names keep what you wrote (unqualified is `*LIBL`). `recreate: true` deletes and creates it,
  so a wrong entry does not stick. Reports show, per target, which library each binding directory
  it uses resolves to (`bindingDirectories`), so an older copy earlier on the library list is visible.
- Commands MC knows are validated (params and values); other names (shop commands) are sent
  as written, so a misspelled command name only fails when it runs.
- Each RPG / COBOL target lists in `writes` the database files it can change (F-specs U/O/A,
  `dcl-f usage(*update/*output/*delete)`, `EXTFILE`, SQL INSERT / UPDATE / DELETE / MERGE) and the
  library each resolves to on the library list. With `protectedLibs`, a write there fails the
  target with the file named. Overrides (OVRDBF) and dynamic SQL are not seen. The check runs after
  the target's `before` hooks (and the global ones), so a hook that copies the file into the
  development library first (CRTDUPOBJ, CPYF) counts. A plan runs no hook: there such a write is
  reported in `writes` with the hook that names the file, and the build checks it again after the
  hooks. When the file still resolves to the protected library after the hook ran, the refusal names
  the hook: the copy must be in a library ahead of it on the library list.
- **Hooks that hang.** The build job's inquiry messages get their default reply (`inquiryReply: "*DFT"`,
  CHGJOB INQMSGRPY), so a hook that would wait in MSGW fails instead (`*SYSRPYL`: the system reply
  list; `*RQD`: wait for a reply); the job keeps it after the build. A hook with `timeout: N` (or the spec's `hookTimeout`) that runs
  longer is looked at from another connection (status, call stack, the locks it waits for and who
  holds them, the message it waits on, its last joblog lines: the report's `timeouts`), then stopped:
  the running command is cancelled, and if it still runs after 10 s its job is ended (ENDJOB *IMMED).
  The target fails with `failedAt: timeout`; after an ENDJOB nothing else of the build runs.
- The report's `hooks` lists every hook command in order with its outcome (`ok`, `planned` in a
  plan, `ignored CPFxxxx`, `failed`). CHGLIBL / CHGCURLIB hooks also run in a plan, so a plan sees
  the spec's library list.

## Generate a spec instead of writing one

```bash
java -jar MC.jar --scan <source-root> --generate-only -o build.yaml -v
```

Scan infers target keys from file names (`NAME.objtype.srctype`, e.g.
`FAM300.module.RPGLE`), finds dependencies (F-specs/`DCL-F`, `/COPY`/`/INCLUDE`
prototypes → service program exports, DDS `REF`/`PFILE`, `EXTPGM`, CL `CALL`,
SQL table refs, binding directories) and writes them in compile-safe order. It also
writes `build.cl`, the same plan as a CL command list. Values scan cannot infer
(binding directories, data areas, CMD `PGM`, hooks) go in `mc-base.yaml` at the scan
root. Copy members (`*.RPGLEINC`, `*.include.RPGLE`) are not targets.

## TOBi / Bob projects

```bash
java -jar MC.jar --from-tobi /home/USER/project -k --json report.json      # build it as it is
java -jar MC.jar --from-tobi project --generate-only -o build.yaml         # or convert once
```

MC reads the project's `Rules.mk` files and `iproj.json` (include path → `INCDIR`) and
builds the same objects TOBi would: object types come from the rules, rule dependencies
are added to MC's own. Targets MC cannot build (C, C++, COBOL, `CRTPGM` from modules,
panel groups, menus, system triggers, make recipes) are logged as `Skipped ...`; check
that list before relying on the build. Scanned file names may carry a TOBi description
after a dash (`ART200-Work_with_article.pgm.sqlrpgle` is `ART200`).

## Import an existing library

In VS Code with MC's MCP server running, use the `import_source` tool (`members`, `into: "repo"`)
instead: the server already has the password from VS Code's prompt. The command line below needs
the credentials in the environment (or MC running on the IBM i); an agent never asks for or types
the password in a terminal or the chat.

```bash
java -jar MC.jar --import MYLIB -o /home/USER/mylib-repo            # whole library
java -jar MC.jar --import "MYLIB/QRPGLESRC,MYLIB/QDDSSRC/ART*,OTHER" -o repo
```

Writes each member as `<SRCPF>/<name>` (one folder per library when several are
selected), plus `mc-import.json` and a scanned `build.yaml`. Names come from the objects
built from the members: OPM programs, DDS files and commands from the object
description, ILE programs and modules from `BOUND_MODULE_INFO`, binder source from
`PROGRAM_INFO`, SQL sources by object name. In the report, `how` says which:
`assumed` members had no object in the library (the scan treats them by source
type: `.rpgle` is a program), `copybook` members are `/COPY`d by others, `other`
members are not a type MC compiles. Review `assumed` before building. `/COPY FILE,MBR`
statements are not rewritten; they still resolve against the members on the system.

## Commands

```bash
java -jar MC.jar -f build.yaml                       # build every target
java -jar MC.jar -f build.yaml --dry-run --json plan.json   # plan only: connects, compiles nothing
java -jar MC.jar -f build.yaml --json report.json    # build + machine-readable report
java -jar MC.jar -f build.yaml -k --json report.json # keep going: every error in one run
java -jar MC.jar -f build.yaml --since origin/master # what git says changed + dependents
java -jar MC.jar -f build.yaml --push /home/USER/build --json report.json   # upload, then build
java -jar MC.jar -f build.yaml --diff                # sources newer than their objects + dependents
java -jar MC.jar -f build.yaml --since HEAD --deployed-only  # changed + only the dependents already in the library
java -jar MC.jar -f build.yaml -c                    # delete built objects at the end
java -jar MC.jar --project . --tool plan --tool build   # MCP tools from a script: one JSON line each, one IBM i job
```

Several calls from a script (one sign-on for all): `--tool <name> --args-json '<object>'` (repeatable, any MCP tool;
add `--ssh` to run over SSH), `--script <file>` (JSON-RPC lines; a method may name a tool:
`{"id":1,"method":"run_command","params":{...}}`), or a `--mcp --socket <path>` server that stays up
with `--socket <path> --tool ...` as its client: `--socket <path> --wait-ready` returns once MC runs on the IBM i (no
`status` polling) and `--socket <path> --shutdown` ends the server. `--confirm` may also go on the server's start, as
every client's default; `--fail-fast` goes on the client call. Failures carry `errorKind`; see "Scripts and shell pipes" in docs/Cli.md.
With `--rpc` (which `--tool` implies) a failed call answers as a JSON-RPC error: a failed build's report is in
`.error.data.result` (`jq '.result // .error.data.result'` reads both). These are for shell scripts and CI: an agent
with the server registered uses its tools, and one that registered it mid-session asks the user to restart the client
(Claude Code: `/mcp`, or quit and `claude --continue`) rather than calling MC through `--socket` / `--tool`.

Flags: `-x` debug, `-v` verbose (combine as `-xv`), `--no-migrate` (skip
member ↔ stream file migration), `--lib <name>` (library for scanned targets).

**Exit codes:** `0` success, `1` a target or command failed (with `--tool` / `--script`: a call failed), `2` invalid
arguments, `3` a `--socket` server could not be reached.

**`-k`, `--keep-going`:** by default MC stops at the first failed target. With `-k` it
skips only that target's dependents (reported as `blocked`) and builds everything else,
so one run reports every broken target. The build still exits `1` when anything failed.

### Incremental builds

- `--since <git-ref>`: seeds are targets whose source file or any `/COPY`/`/INCLUDE`d
  file changed since the ref (committed, uncommitted and untracked files); every
  dependent is added. Use it in CI and agent loops. It assumes the objects from the
  ref's build already exist.
- `--diff`: compares source modification times with object creation times. A fresh
  clone makes every file look new, so prefer `--since` in CI.

### Building from a laptop or CI (`--push <ifs-dir>`)

Relative `SRCSTMF` paths are resolved on the IBM i, so the sources must be in the IFS.
`--push` uploads the local git repository (every tracked and non-ignored file, or only
the changed ones with `--since`) to `<ifs-dir>` over MC's own connection, keeping the
repository layout, as UTF-8 stream files. It then runs `CHGCURDIR` to the pushed copy
of the spec's directory before the spec's own `before:` hooks. Remote mode needs `.env`
(`IBMI_HOSTNAME`, `IBMI_USERNAME`, `IBMI_PASSWORD`). Do not also put a `ChgCurDir` in
the spec: it would run after MC's and point the job back at the old directory.

## The build report (`--json <file>`)

```json
{ "success": false, "built": 27, "failed": 1, "skipped": 0,
  "targets": [
    { "target": "MYLIB.ART201.PGM.RPGLE", "status": "failed",
      "command": "CRTBNDRPG PGM(*CURLIB/ART201) SRCSTMF('QRPGLESRC/ART201.pgm.rpgle') ...",
      "error": "QRPGLESRC/ART201.pgm.rpgle:100:10 RNF7030 The name or indicator OPTXX is not defined.",
      "errors": [ { "file": "QRPGLESRC/ART201.pgm.rpgle", "line": 100, "column": 10,
                    "endLine": 100, "endColumn": 14, "id": "RNF7030", "severity": 30,
                    "message": "The name or indicator OPTXX is not defined." } ],
      "joblog": [ { "time": "...", "id": "RNS9310", "severity": 50, "text": "Compilation failed. ..." } ] },
    { "target": "MYLIB.ART202.PGM.RPGLE", "status": "not_built" } ] }
```

- `status`: `built`, `failed`, `skipped` (`--since`/`--diff`, unchanged), `planned` (`--dry-run`),
  `blocked` (`-k`: depends on a failed target), `not_built` (never reached: without `-k`
  MC stops at the first failed target).
- `errors` come from the compiler's EVFEVENT member (needs `OPTION(*EVENTF)`, the
  default). `file` is relative to the spec's directory (or the pushed copy of it);
  errors inside copy members point at the copy member's own file and line. For SQLRPGLE,
  errors from the RPG step are mapped from the precompiler's temporary member back to
  your source line; errors inside SQL-generated code point at the SQL statement's last
  line.
- **Severity:** `00` informational (e.g. RNF7031 "not referenced", CPC5D0B "Service program
  created"; many per compile, safe to ignore: they are in `messages`, not `errors`), `10` warning. Anything above the compile's `GENLVL`
  (default 10) stops the compile, so **severity `20` and up are the errors to fix**.
  The compiler's final `RNS9308` summary record has line 0; skip it.
- Binder failures (`CPD5D02 Definition not found for symbol 'X'`) have no `file`: a
  procedure's module or service program is missing from the spec or its binding
  directory. `joblog` names the symbol.
- A top-level `error` means a failure outside any target (global hook, connection).
- `warning` on a target: a destructive step (an existing PF or binding directory deleted and created
  again), or a source member this project's builds did not write (or that changed since) that would be
  replaced by the stream file's copy (DDS and OPM sources compile from a member: display files, PF/LF,
  CLP, RPG III). `plan` shows it first. `build` does not replace such a member: the target fails with
  `failedAt: replaceMember`. Show the user which members; only if they agree build again with
  `replaceMembers: true` (it replaces every such member of that build). MC records the members it
  wrote in `.mc/members.json`.
- `failedAt` on a failed target: `compile`, `hook` (a hook before or after the compile),
  `tests` (compiled, then its RPGUnit run failed), `timeout` (a hook ran past its timeout),
  `cancelled` (the `cancel` tool), `protectedLibs` or `replaceMember`. `errors` and `joblog` are
  the compile's own; messages sent while the hooks ran (a test run's runtime messages, a CPYF)
  are in `hookJoblog` and are never compile errors.
- `tests`: one entry per `RUCALLTST` hook that ran, as JSON (see "Test data").
- `timeouts`: per hook past its timeout, its `target`, `command`, `seconds`, the `job` as it was
  (`status`, `callStack` newest call first, `locksWaitedFor` with `heldBy`, `waitingFor`,
  `joblogTail`) and how it was `stopped`. `cancelled`: how the `cancel` tool stopped the build.

## MCP server

`java -jar MC.jar --mcp -f build.yaml` serves the spec over stdio (Model Context
Protocol). One IBM i job stays open across calls, and the spec is re-read on each call.

| Tool | Arguments | Returns |
|------|-----------|---------|
| `build` | `files` (changed sources, relative to the spec) or `since` (git ref): those and their dependents; or `targets` (names, `NAME.TYPE` or target keys): exactly those, e.g. `impact`'s targets plus dependents to rebuild a chain; none = everything. `deployedOnly` (with `files` or `since`, default `false`): the changed targets build, and only the dependents whose object is in the library (a binding directory too; SQL objects stay in): the others are `skipped` with a `reason` and listed in `leftOut`. `keepGoing` (default `true` in this tool; the command line stops at the first failure unless `-k`), `minSeverity` (default 20), `wait` (seconds, default 20, up to 120), `replaceMembers` (see `warning` above), `noOverwrite` (default `false`, `true` with `--no-overwrite`: a plan runs first and the build is refused, nothing run, when an object it would replace is there and this project did not build it, i.e. it is not in `.mc/built-objects.json`; an object recreated by hand after MC built it still counts as this project's), `globalHooks` (default `true`; `false` leaves out the spec's global hooks this time, all but CHGLIBL, CHGCURLIB and CHGCURDIR: a quick rebuild of a few targets once a build in this session ran them and nothing undid their setup; counted in `globalHooksLeftOut`), `showExternal` | The build report above, compacted: unchanged (skipped) targets only counted (`skippedNote`; `showSkipped: true` lists them), `summary` per target first, messages below `minSeverity` and duplicates dropped, joblog severity 30+ in `errors`; `warnings` (e.g. two sources for one object; one already in the last answer is only counted in `warningsShownEarlier`); `isError` when the build failed. A build still running after `wait` keeps running and returns its `buildId`, `stage`, `target`, the command `running` (`kind`, `forSeconds`, `timeoutSeconds`) and the job's last joblog lines: follow it with `build_status`. One build at a time: while it runs, tools that use the build job are refused (`sql`, `find_object` and `find_source` with a read-only `connection` still answer). `signatureChanges`: a service program it built whose signature changed (new or removed exports), its callers in that library still bound to the old one (they fail with MCH4431) and the `rebind` commands (`UPDPGM ... MODULE(*NONE)`, run them with `run_command`, or build the callers); `warnings` names two sources of one object only for objects this build compiled |
| `build_status` | `buildId` (default: the latest), `wait` (seconds, default 0, up to 120) | Running: where it is, as above. Ended: the whole report, as `build` returns it. Never queued behind the build |
| `whats_running` | none | From a connection of its own, never queued: the build's stage and command, the tool call using the build job, and the job: `status` (`RUN`, `MSGW` waits for a reply, `LCKW` waits for a lock, `DEQW`, `TIMW`, ...), `callStack` (newest first, QSYS / QSQL left out), `locksWaitedFor` with the jobs holding them (`heldBy`), `waitingFor` (the inquiry message, in MSGW), `joblogTail`; `runCommand` while a `run_command` runs (its command and `forSeconds`). Reads only |
| `cancel` | `buildId`, `confirm` | Without `confirm`: what runs and the job's status; show it to the user. With `confirm: true`: cancels the running command and, if it still runs after 10 s, ends the job (ENDJOB *IMMED; MC reconnects at the next call; a CL command such as DLYJOB, or a job in MSGW / LCKW, usually needs the ENDJOB). Between commands (e.g. while the sources are pushed) it stops at the next command. Nothing more of the build runs, failure hooks included; the report says `cancelled`. Stopping the call in VS Code does not stop the build on the IBM i: this does. With no build running and no `buildId`, it stops a `run_command` that hangs (a CALL, a MSGW) the same way; the answer has `runCommand` instead of `build` |
| `plan` | same as `build` | The report with `planned` targets; compiles nothing. A dependency cycle (each target needs the next one built first) is not a report: the answer is JSON with `error: "dependencyCycle"`, the `cycle` and the `unresolved` targets. `wouldReplace`: the objects it would replace that this project did not build (what `build` with `noOverwrite` refuses); with `deployedOnly`, `leftOut` lists the dependents it leaves out |
| `impact` | `object`: a target as `plan` names it (`ARTICLE`, `SRV_BASE36.MODULE`, `LIB/NAME`, the target key), or a source or copybook file (`BASE36_H`, `qrpgleref/base36_h.rpgleinc`, `QRPGLEREF,BASE36_H`); `deployedOnly` (also on `build` / `plan` by `files` or `since`) | The object's targets and every dependent, in build order (pass both lists to `build` as `targets`); `bindingDirectories`: binding directories that list it, apart (the change does not need them rebuilt; a build by `files` or `since` still recreates them); for a file also `sources`, the files it matched (the targets compile them or copy them in). Then the `library` is checked: `sourceOnly` lists the targets whose object is not there (never built, or deleted: rebuilding the chain creates them), `presenceUnknown` the SQL objects it cannot tell by name; `deployedOnly: true` leaves `sourceOnly` out of the lists. When the IBM i cannot be checked, `presence` says why and the lists are the sources' |
| `open_project` | `path` (absolute), `sync` | Opens or switches the repository the tools work on. Needed when `status` says `no project` (MC started outside a repository: clone it, then open it); a switch waits until no call is running. Over SSH the next call uploads its sources; `sync: false` (or the server option `--no-initial-sync`) uploads only the spec files (`Rules.mk`, the top-level `*.yaml`, `--spec`) at MC's start, so `sql`, `find_object`, `inventory`, `run_command` and `status` can check the IBM i before anything else is written there (`status` → `sync`: `wouldUpload`, `wouldRemove`, `notOurs` = files in a `--push` folder it would replace or delete that this project did not upload); the first call that reads the sources (`plan`, `build`, `impact`, `call_program`, ...) uploads the rest |
| `clean` | `confirm`, `formerTargets`, `since`, `keep` | Without `confirm`: lists the target objects that exist in the current library (the build's: the spec's `curlib` / `libl` are applied first; refused when it is in `protectedLibs`) (`wouldDelete`) and deletes nothing. Show that list to the user; only after they agree call it again with `confirm: true`, which deletes them (dependents first), their EVFEVENT members, and the source members MC's builds created for them (DDS and OPM sources compile from a member: `membersWouldRemove` / `membersRemoved`; a member that was there before MC wrote it, or changed since, is never removed; one a lock kept is retried by the next `clean`). Only the current library: a target with a library of its own is listed in `notDeleted`. `formerTargets: true`: instead, the objects MC built for targets since taken out of the spec (recorded in `.mc/built-objects.json`; `plan` and `build` list them in `formerTargets`). `since: "<inventory name>"`: instead, what is new in the current library since that `inventory` (objects created since or created again, by builds, hooks, called programs; source members; files in its IFS folder, not MC's own `.mc/`): only this user's objects, members of this user's files, files whose real folder is inside the inventory's; a type without a delete command, or an IFS listing cut at 5000 files, is listed in `notDeleted`. What is new may be another session's (same user, same library): show the list, and pass `keep: ["NAME *TYPE", "FILE(MBR)", "/path"]` with `confirm: true` for what stays. `confirm` deletes only what the last preview of that inventory listed (something newer is in `notDeleted`) |
| `inventory` | `library`, `ifs`, `save` | What a library holds now (default the current library): `objects` (name, type, attribute, owner, created) and source `members` (created); with `ifs` (absolute folder) its files (path, size, modified, owner, link), listed by MC on the IBM i (over SSH) without following symbolic links, up to 5000 (`truncated`). `save: "<name>"` keeps it in `.mc/inventory/` (in the IBM i copy over SSH: `clean_remote` deletes it) for `clean` `since`. Take one before a session that runs hooks, programs or dumps, then `clean since` removes only what the session added. Reads only |
| `run_command` | `command`, `confirm`, `ignoreErrors`, `pase`, `timeout`, `wait` | One CL command in MC's job (this user, the spec's library list), e.g. SBMJOB / ENDJOB to start or stop an application after a deploy. Refused when it names a `protectedLibs` library, or when the spec has none (the refusal names the file and the line, e.g. `protectedLibs: [PRODLIB1]`; ask the user for the production libraries, at setup if you can: `--doctor --project <repo>` shows it); nothing else about its effects is checked. Allowed on `protectedLibs` (and without them): the display commands that only read (`DSPFFD`, `DSPFD`, `DSPDBR`, `DSPPGMREF`, `DSPOBJD`, `DSPOBJAUT`, `DSPBNDDIR`, `DSPPGM`, `DSPSRVPGM`, `DSPMOD`, `DSPLIB`, `DSPLIBD`, `DSPDTAARA`, `DSPCMD`, `DSPMSGD`), every parameter in keyword form, run as QSYS's: `OUTPUT(*PRINT)` goes to spool (`spool` reads it), an `OUTFILE` must be `*CURLIB/NAME` (current library not protected) or `QTEMP/NAME` (read it with `sql` in the same job; `readsOnly` in the answer). Without `confirm`: the command, job, user and current library; show it to the user, then `confirm: true`. Returns `success` and the job's `messages`; a failure also `error`, why in one line (the escape message, its diagnostics once per message id, and for `CRTSQLCI` / `CRTSQLRPGI` / the other SQL precompilers and `RUNSQLSTM` (whose escape is only `SQL9010`) the messages of the listing they spool, also as `listing`: no `spool` or `sql` call needed to see them). `ignoreErrors: ["CPF2105"]` (like `MONMSG`): when every escape message it ended with is listed, it succeeds with `ignored` and `ignoredError` (a `DLTF` of a file that may not be there; a `--batch` script still exits 0); never a cancel. A throwaway project with no spec file can get its list from `--protected-libs PRODLIB1,PRODLIB2` (or `MC_PROTECTED_LIBS`) when MC starts; a `--script` whose `run_command` would be refused stops before connecting. `QSH` / `STRQSH`: what the Qshell command prints (stdout and stderr: `gcc`, `ld`) comes back in `output` (its last 200 lines; `outputLines` when there were more) with `exitStatus` (`signal` or `exception` when it did not end normally), not in a QPRINT spool (MC sets `QIBM_QSH_CMD_OUTPUT` to a file of its own for that call, reads it, deletes it and puts the job's value back); `success` is the CL command's, `exitStatus` the Qshell command's. `pase: true`: `command` is a PASE shell line (`cd /home/USER1/app && gzip -dc app.tar.gz | tar xf -`), run by `/QOpenSys/usr/bin/sh -c` through QSH, no CL quoting: its pipes are PASE pipes (Qshell's between PASE programs can hang; the preview warns of a `QSH` with `|`). It runs on a thread of its own: past `wait` seconds (default 60, up to 120) it answers `running` with a `buildId` and goes on (`build_status` with it brings the answer, `whats_running` shows the job, `cancel` stops it), and meanwhile the other tools that use the build job answer busy at once (`ifs_read` / `ifs_list` still answer, on the read-only connection). `timeout` (seconds): past it the job is looked at (`timedOut`: status, call stack, locks, joblog) and the command stopped, cancel then ENDJOB. Logged in `.mc/commands.log`. It always runs in the build job (`job` in the answer), never in a command server job (`QZRCSRVS`: `call_program` / `debug_program` start one, one more sign-on). Prefer it over writing a program only to run a command |
| `joblog` | none | The job's messages since the previous `joblog` call |
| `clean_remote` | `confirm`, `since`, `keep` | Only with `--mcp --ssh`. Deletes MC's own IFS files on the IBM i: this project's uploaded copy and MC's jar (kept while another MC server runs from it). Stops MC there first; the next tool uploads both again. Library objects stay (`clean`), unless `since` names an inventory taken with `save` at the start of the session: then it first deletes what is new since it, as `clean since` does (objects and members in the current library, files in the inventory's IFS folder, only this user's; `sinceClean` in the answer, `keep` as for `clean`), and stops there if that fails: the end of a session in one call. Without `confirm`: what would go; show it to the user, then `confirm: true`. Use it instead of `--clean-remote` while the server runs. Runs over the session's SSH connection (no new sign-on while it is up) and refuses while a call is still running there. The answer is JSON: `done`, and `remains` (what is still on the IBM i, read over the same connection: `mcFolder`, `mcProcesses`, `currentLibrary` = MC's `inventory` of it when MC there had its connection open, `signOns`, `signOnBudget`), so no call (and no sign-on) is needed after it to check |
| `sql` | `statement`, `maxRows`, `maxColumns`, `connection`; `format`, `file`, `table`, `set` | Read-only query results: `columns`, `rows`, `rowCount`, `moreRows` when capped. With `format` (`csv`, `json`, `md`, `inserts`) the whole result goes to `.mc/results/<file>` on the PC (every column, exact values, up to 10000 rows); the answer gives the `file` and `firstRows`. `inserts` writes INSERT statements into `table` (default: the query's only FROM table) with typed literals, leaving out columns Db2 generates (identity, row change timestamp, ROWID, generated expressions; `generated: "keep"` keeps identity values with `OVERRIDING SYSTEM VALUE`); `set` replaces columns on the system read (masked ones must be). A column that does not exist (SQL0206) comes back with the columns of the query's tables, and a named argument a routine does not have (SQ20483, SQLSTATE 4274K: a QSYS2 table function's filter) with that routine's parameter names. Past `maxColumns` the answer says `columnsOmitted` and names them in `omittedColumns`: name the ones you need in the SELECT. A value longer than 500 characters is cut with `...` and named in `cutValues` (`row`, `column`, `length` in characters); `format` gives exact values. `SYSTOOLS.SPOOLED_FILE_DATA` fails here (it writes a QTEMP work file, which sql's read-only guard refuses): read spooled files with `spool` |
| `find_object` | `name`, `type`, `connection` | Libraries holding the object, `resolvesTo` on the library list, `authorized` per library |
| `copy_rows` | `connection`, `from`, `where`, `set`, `to`, `deleteWhere`, `confirm` | Copies rows from a table on a read-only connection into a table of the current library (see below). Without `confirm`: the rows, the first three and the statements; show them to the user, then call with `confirm: true` |
| `compare` | `object`, `type`, `connection` | The object on the build system and on a read-only connection side by side (library, create / change timestamps, per module the source member, the source change timestamp its compile recorded, the module's create timestamp), `differences` and `sameRecordedSource` |
| `status` | none | `state`: `ready` (the tools work), `starting` (over SSH, MC is still starting on the IBM i), `failed` (`error` says why) or, over SSH, `no project` (call `open_project`; locally `project: none`). Version, IBM i user, current library and library list the tools use, project folder and spec, `protectedLibs`, `uploadFolders`, `uploadSources`, `screenCcsid`, `connections` (each one's `state`, e.g. `auth-failed` with why), `hostConnections` (every connection to the IBM i: purpose, job, `openedAt`, `opens`, `reopens`, reason, `totalOpens`; each open is a sign-on, see `--single-connection` in docs/Cli.md), `tls` when Java has no CA store (screen_open over TLS fails until it is fixed and the server restarted); over SSH also the host (`system`), the start-up stage and, while MC is not running on the IBM i, `ibmi` (`connecting` / `disconnected`) with why and `reconnectCost`; the next tool that needs the IBM i connects again (status itself does not). Over SSH also `signOns`: `ssh`, `ibmiEarlierSessions`, `ibmiThisSession`, `total` over the server's life, for the build system's host (the PC's read-only connections and 5250 sessions are not in it; `complete: false` when a count is not known yet); a reconnect starts a new MC on the IBM i, so its `hostConnections` count starts again. `signOnBudget` with `--max-sign-ons N`: `max`, `used`, `left`, `spentOn` (every sign-on of this server: SSH, 5250, MC's connections on the IBM i; once none are left, a call that needs one is refused before it signs on). `sync` while only the spec files are up (`open_project` `sync: false`). Answers even when MC could not sign on. Over SSH, `orphanedJobs` (with `orphanedJobsNote`): the database jobs an earlier MC that did not end well (a hung command, a killed server) left serving this user (`job`, `status`), never this server's or a running session's, nor one back in its pool; one can serve another connection of this user since, so look at its joblog first. Nothing is ended: `run_command ENDJOB JOB(...) OPTION(*IMMED)` after the user agreed. The Qshell and PASE jobs its command started are not listed (MC's own process there is a PASE job too): this user's active jobs show them. Call it first when something looks off |
| `call_program` | `program`, `parameters`, `checkRows`, `confirm` | Runs a program the project builds (current library only) with typed parameters; returns the parameters as the program left them, `success`, messages and the job's spooled output (QPRINT: `DSPLY` shows nothing in its batch job). A program with a display file (WORKSTN) stops at its open (`RNX1217`): the preview flags it in `displayFile`; run those with `screen_open`. Refused when its source can write to a `protectedLibs` library, or writes files and the spec has no `protectedLibs`. Without `confirm`: what it would run, the files it can change, and `otherEffects`: what the source names besides database writes (SBMJOB, ENDJOB, QSH, QCMDEXC, CALL, IFS commands, ...), which nothing checks; an empty `writes` does not mean harmless. After a build, the next call runs in a new job (`newJob`), so it uses rebuilt service programs. `checkRows` (up to 5 `{sql, key: [columns]}`, 1000 rows each) runs the queries before and after the call: `rowChanges` lists per query the rows `inserted`, `deleted` and `changed` (`{key, columns: {COL: [before, after]}}`), so one call checks what the program did to the data. The key must be unique and never NULL; a row whose key changes shows as deleted and inserted. The queries read like `sql` on the build system |
| `debug_program` | `program`, `parameters`, `breakpoints` (source lines, or `{line, module}`), `variables` (names; `DS.SUBFIELD`, `ARR(3)`), `maxHits` (per breakpoint, default 10, up to 50), `checkRows`, `confirm` | `call_program` with breakpoints: at each stop the variables are read and the program goes on by itself. Returns `call_program`'s answer plus `breakpoints` (the ones set; a line without a statement is not set) and `stops` `[{module, line, hit, variables}]` (a data structure shows each subfield), `debugNotes`. Same refusals and preview as `call_program`; display file programs are refused (STRDBG in `screen_open` for those). Needs a debug view (MC compiles with DBGVIEW *ALL / *SOURCE). The values are the program's memory, production data it read too: nothing masks them. The first run creates the helper program MCDBG in the current library (C, from MC's jar; refused when that library is in `protectedLibs`). A call that times out ends its job and loses its stops. It stops only at statements of a debug view (the source debug APIs): never at a machine or MI instruction address, so nothing before a program's first statement (an OPM program's compiler-generated start-up) can be seen; for an OPM program the classic OPM debugger in a 5250 session is the route (not built in; checked on PUB400 with an RPG/400 program): `STRDBG PGM(LIB/PGM) UPDPROD(*YES) OPMSRC(*NO)`, `ADDBKP STMT('/1') PGMVAR(NAME) PGM(PGM)`, then CALL stops at MI instruction /0001, before any of the program's instructions run (static storage holds its activation-time initial values), and shows the variable; F10 then `DSPPGMVAR PGMVAR(NAME) OUTFMT(*HEX)` shows a field or data structure in hex, but only within its declared length: no storage by offset, so a byte the compiler uses without a name stays out of reach |
| `spool` | `file`, `job`, `number`, `startLine`, `maxLines`, `list` | The signed-on user's own spooled files only. Without `file`: the newest 30 (`file`, `number`, `job`, `pages`). With `file`: its lines (300, up to 2000), the newest of that name unless `job` / `number` say which; `more` gives the next `startLine`. MC's server jobs run as `QUSER`, so their output (compile listings, a call's QPRINT) is in `nnn/<user>/QPRTJOB` with every earlier spooled file of the user: tell this session's by `job`, `number` and `created`; a submitted job's log is its `QPJOBLOG` |
| `upload_file` | `file`, `to`, `name`, `extract`, `clean`, `eol`, `confirm` | Uploads a file of the project folder, or of a folder in the spec's `uploadSources` (a built jar, test input, a workspace's shared sources: `../shared/ddl.sql`), to an IFS folder in the spec's `uploadFolders` (or below it); the preview shows its `localPath`. `extract: true` (a `.zip`, `.tar`, `.tar.gz` or `.tgz`, without `name`): its files and folders go into `to`, each written as a single upload is; only files and folders, names that stay inside `to` (up to 1024 characters, 32 folders deep), up to 5000 entries and 512 MB unpacked, else nothing is written; the preview shows `files`, `folders`, `unpackedBytes`, `firstFiles` and what it `replaces`. Text files are tagged UTF-8 (CCSID 1208): sources, SQL, scripts, C/C++ (`.c`, `.h`, `.cpp`, `.hpp`), Rust (`.rs`, `.toml`), `.exp`, `.awk`, `Makefile`, ...; other files' bytes are copied as they are (their CCSID tag is the system's default for a new file). The scripts PASE reads line by line (`.sh`, `.bash`, `.ksh`, `.awk`, `.exp`, `.mk`, `Makefile`) go with LF line ends (a CRLF from Windows would leave a `\r` in each line; the preview's `eol` says how many); `eol: keep` sends them as they are, `eol: lf` converts any text file. Several files in one preview and one confirm: an archive with `extract`; `clean: true` with it deletes the files under `to` the archive does not have (a static site's old content-hashed bundles), once every file of the archive is in place (`wouldDelete` in the preview, `deleted` after; names compared as the folder does: `/home` does not tell `Main.js` from `main.js`). Web files (`.css`, `.svg`, `.mjs`, `.map`, `.scss`, `.jsx`, `.tsx`) are text, tagged UTF-8. A symbolic link that leads out of `uploadFolders` is refused; the file replaced is kept until the new one is in place. Without `confirm`: the file, `bytes`, `sha256`, the target path and what it `replaces`; show it to the user, then `confirm: true` only if they agree. Logged in `.mc/uploads.log`. With no `uploadFolders`, ask the user which folder before adding one |
| `download_file` | `path`, `name`, `dest`, `confirm`, `member`, `toCcsid` | Copies an IFS stream file to the project's `.mc/results/` on this PC byte for byte (no CCSID conversion): `bytes`, `sha256`, `modified`, `file`. `dest` instead of `name`: a path on this PC (a file, or a folder it goes into), folders made; `replaced: true` when a file was there. In the project folder it needs no confirm; outside it (also through a symbolic link) the call without `confirm` only previews (`wouldWrite`, `replaces`, `createsFolder`, nothing downloaded and no copy made): show the user, then call again with `confirm: true` (or `--confirm` in a `--batch` script). Those downloads are logged in `.mc/downloads.log`. Never into a `.git`, `~/.ssh`, `~/.gnupg`, `~/.aws` or `~/.kube`, even confirmed. `member` (`LIB/FILE/MBR` or `LIB/FILE(MBR)`, instead of `path`; `QTEMP` is the job `run_command` runs in, e.g. `QTEMP/QSQLTEMP/PGM1` after a `CRTSQLCI`) or `toCcsid` (a path converted as text): MC's job copies it into a stream file first (`CPYTOSTMF ... STMFCCSID(1208)` by default for a member; `CPY ... TOCCSID`) and deletes that copy after the download, so no staging folder of your own is needed. Files land with the user's umask (e.g. 0644). Over SSH it uses the open connection (no new sign-on); otherwise the file host server. Reads only on the IBM i; use it for binary probe output instead of hex chunks through `sql` |
| `ifs_read` | `path`, `startLine`, `maxLines`, `tail` | Lines of an IFS stream file in one string `text` (a log's `tail: 50`, a header, a script, what a PASE command redirected): `size`, `ccsid` (its tag), `decodedAs` (UTF-8 when the bytes are valid UTF-8 whatever the tag says, as when a PASE `>` wrote UTF-8 into a file tagged EBCDIC; else the tag's CCSID), `lines`, `startLine` / `endLine` and `next`. Default 200 lines, up to 2000 and 64 KB; a file over 4 MB: its first 4 MB, or its last with `tail` (`window`); a symbolic link is followed (`linkTo`). Reads only, on the job's own connection (no sign-on of its own) |
| `ifs_list` | `path`, `limit` | One level of an IFS folder: each entry's `name`, `type` (`file`, `dir`, `link`), `size`, `ccsid`, `mode` (`755`), `owner`, `changed`, `link`; a file's path gives that file alone. Default 200 entries, up to 5000 (`more`). Reads only (`inventory` lists a whole tree to compare later) |
| `download_object` | `object`, `objects`, `type`, `name`, `dest`, `confirm`, `dataCompression` | Saves an object (`LIB/OBJ`, a generic `LIB/ORD*` or `LIB/*ALL`; or `objects`: several `LIB/OBJ` of one library into one save file; `type` e.g. `*FILE`, `"*FILE *DTAARA"`, `*ALL`, default `*MODULE *PGM *SRVPGM`) into a save file and copies it to `.mc/results/` on this PC as `<LIB>_<OBJ>[.TYPE].savf` (`<LIB>_A+B.savf` for objects, `<LIB>_-ALL.savf`): the raw objects, restored with `RSTOBJ`. MC's job runs `SAVOBJ ... UPDHST(*NO)` (the save history stays) into a save file in `QTEMP` and deletes it and the stream-file copy after the download: no library of the user's is written. Needs the authority `SAVOBJ` needs; a `*FILE` in use elsewhere may be refused and cannot be updated while saved; up to 512 MB. Over SSH on the open connection (no new sign-on). `dest` and `confirm` as in `download_file`; `dataCompression` is SAVOBJ's `DTACPR` (`*NO`, `*YES`, `*LOW`, `*MEDIUM`, `*HIGH`, `*DEV`). Use it instead of `DLTF` + `CRTSAVF` + `SAVOBJ` + `download_file` + `DLTF`: one call, nothing to clear first, the save file deleted even when a step fails |
| `find_export` | `symbol` | Service programs on the library list exporting it, binding directories that list them, project sources exporting it. First stop for `CPD5D02 Definition not found` |
| `find_source` | `objects` (`NAME`, `LIB/NAME`, optionally `NAME *TYPE`), `connection` | Where each object was compiled from (members per ILE module, stream files, binder source), its `/COPY` members, and a `status` per source: `ok`, `changed_since_compile` (may not match the object), `missing`. Reads only |
| `screen_open` | `confirm`, `port` (default 992, TLS), `ccsid` (default: the system's QCHRID code page, or `MC_5250_CCSID`; 37 if unknown), `waitSeconds`, `libraryList` (default `true`), `raw`, `record` | Opens a 5250 session (green screen) on the build system and signs on as the build connection's user, one attempt, through the same sign-on guard. Without `confirm`: what it would open. Returns the first screen after sign-on (see `screen`); with `libraryList` it first runs CHGLIBL with the build job's library list (the spec's) on the first command line (`===>`) and returns the screen after it, `libraryList` saying what ran and the message line (no CHGLIBL by hand); over SSH it first waits for MC to start on the IBM i (up to 600 s), and when that library list is not known it opens nothing and says why (`libraryList: false` neither waits nor starts MC); a Display Messages screen shown at sign-on is left with F3 and its lines come back in `skipped`. TLS trusts Java's certificates, on Windows also the Windows trusted roots (where a company CA usually is), and `MC_TRUSTSTORE` (a `.pem` / `.cer` CA certificate, or a `.jks` / `.p12` with `MC_TRUSTSTORE_PASSWORD`) set in `.vscode/mcp.json`'s `env`; the certificate must name the host. `job`: the session's job, `number/user/name` (its name is the display device the sign-on screen shows) and `status` |
| `screen` | `waitSeconds`, `raw`, `record` | The session's screen: numbered `screen` lines, `cursor`, input `fields` (`field` number, `row`, `col`, `length`, `label`, `value`; `hidden` for password fields, no value), `state` (`waiting for input`, `busy`, `input error`); `rebuiltObjects` when a build rebuilt programs or service programs while the session was open (the build report says so too, in `screenSession`): a program that already ran in this job keeps the old copy (default activation group until sign-off), so `screen_send` SIGNOFF, `screen_close`, `screen_open` to run the new code. `raw: true` (also on `screen_open` / `screen_send`) adds `hostWrites` (each record the IBM i sent since the last key, hex: GDS header and data, as the telnet stream carried it) and `allFields` (every field the host defined with Start Field, input and output-only, in tn5250-rs's field names: `id`, `row`, `col`, `len`, `input`, `hidden`, `attr` and its `display` meaning, for input fields `ffw`, `shift`, `numeric`, `upper`, `modified`, `bypass`; `protected`, `label`, `value`, null when hidden). `record: true` writes every record in and every key out to `.mc/results/screen-<time>.jsonl` in tn5250-rs's recording format (its replay and codec tools read it; the records in are exact, as are `hostWrites`, so a nondisplay field the program itself filled is in them; the keys out have hidden values as `***` and the bytes sent are never written; nothing before the sign-on); `record: false` stops |
| `screen_send` | `fields` (`{"1": "text"}` by field number, or `{"row,col": "text"}`), `command` (one CL command for `===>`, instead of `fields`), `ask` (hidden fields by number or `"row,col"`), `key` (Enter, F1-F24, PageUp, PageDown, Help, Print, Clear, Attn, Reset), `cursor` `{row, col}`, `waitSeconds`, `raw`, `record` | Types the values (each a field exit), presses the key and returns the next screen. For a CL command on a command line (`===>`), `command` types it there when it fits (a menu takes 153 positions), else opens the Command Entry display (`CALL QCMD`, 313 positions, when the screen is a CL command line) and types it there (`commandEntry` in the answer; longer needs `run_command`); goes only with `key`, `waitSeconds`, `raw` and `record`. A hidden field's value is never passed: name it in `ask` and MC asks the user for it in a password box (MCP URL elicitation, a page on 127.0.0.1 that VS Code opens, when the client offers it; else a dialog of MC's own on the desktop), types it and never logs or returns it. If the user cancels, nothing is typed or sent |
| `screen_close` | none | Closes the session; sign off first. Waits up to 15 s for the job to end and says so: `job` (`number/user/name`), `ended: true`, or its `status` with the `ENDJOB` that ends it. Over SSH the job is looked up through QShell's `db2` on the open SSH connection (no sign-on); without such a connection only the name is known |
| `import_source` | `objects` and/or `members` (`LIB/SRCPF/MBR*`), `into`, `dryRun`, `refresh` | Copies those sources (and their copybooks) into the project with MC's names. `into: reference` (default) writes read-only copies to `.mc/sources/<LIB>/<SRCPF>/`, git-ignored and never built; `into: repo` adds them as build targets and keeps files already there (`kept`). Every file comes back with its project-relative `path`; anything missing is in `notImported` ("member X not found in LIB/SRCPF") while the rest is still imported; `copybooks` counts the copy members found. `dryRun: true` checks what exists and lists `wouldWrite` without writing; use it first when the member list came from the user |

### Other IBM i systems (read-only connections)

The spec can name the system builds go to and other systems the tools may only read, e.g. to check
what runs in production or to bring rows from it into the development library:

```yaml
connections:
  build: SYS1                  # Code for IBM i connection; the tools refuse to run on another one
  readOnly:
    - name: SYS2               # a Code for IBM i connection
      libraries: [LIB1, LIB2]  # the only libraries read there (also its library list)
      maxRows: 500             # most rows one query or copy reads there (default 1000)
      maskColumns: [COL3]      # sql shows them masked; copy_rows must replace them in set
```

- `sql`, `find_object` and `find_source` take `connection: SYS2` to read that system instead. Only
  its `libraries` (and the catalogs `QSYS2`, `SYSIBM`, ...) are read; the JDBC connection is read
  only. `build`, `call_program`, `clean` and `import_source` never run there. `maskColumns`
  hides those values in `sql` results. Do not ask for a masked column another way (inside an
  expression, renamed, or through another query): to take its rows elsewhere, replace it in `set`.
  Never copy its values into the chat or the repository.
- `compare` with `object` shows the object on both systems: whether the other system runs the
  source you changed (same source member and recorded source change timestamp per module).
- `copy_rows` reads rows there (`from`, `where`) and inserts them into a table of the current library on
  the build system (`to`, default the same name) with their exact values: numbers, dates and timestamps
  are not retyped or rounded. `set` replaces columns on the other system (SQL expressions, quote
  strings), so replaced values never leave it; `maskColumns` must be replaced. `deleteWhere` clears
  those rows in the target first, so copying again gives the same rows. Never into a `protectedLibs`
  library or outside the current library. More rows than `maxRows` fail instead of copying part.
  Preview first, then `confirm: true`; confirmed copies are logged in `.mc/copies.log`. Replace personal or
  company data columns in `set` before `confirm`: without that `set`, do not confirm the copy, and never
  bring those values into the chat or the repository.
- MC opens a read-only connection on first use. Its password comes from its own VS Code password
  prompt (`--setup-vscode` adds one per read-only connection in the spec), or, outside VS Code, from the
  `IBMI_PASSWORD_<NAME>` variable in the MCP entry's `env` (name upper case, other characters as `_`) with the host from
  Code for IBM i's settings; never ask for it in chat.

### Sign-on failures (never lock the user's profile)

IBM i disables a profile after a few failed sign-ons (`QMAXSIGN`). MC signs on once per try, and after
IBM i rejects a password it stops signing on to that system: every tool returns the reason
(`isError`), and a restart with the same password (VS Code keeps typed inputs) does not try again.
`status` lists every connection with its `state` (`connected`, `auth-failed`, `not connected`,
`error`).

After any authentication error (`rejected the password`, `Auth fail`, `CPF22E2`, `CPF22E3`, ...),
do not call another tool on that connection and do not retry. Show the user the error and ask whether
they want to type the password again. Terminal agents (Claude Code, Codex, Grok, OpenCode): the user changes the
password where the MCP entry reads it (`IBMI_PASSWORD_COMMAND` / `IBMI_PASSWORD_FILE`) and restarts the MCP server in
the client; see "After an authentication error" in the `mastercompiler-setup` skill. In VS Code, give them these steps
(the error lists them too):

1. Command Palette (Ctrl+Shift+P) → **MCP: Reset Cached Inputs**.
2. Command Palette → **MCP: List Servers** → `mastercompiler` → **Restart Server**. VS Code shows its
   password prompts again.
3. They type the current password in that prompt. Never ask for it in the chat.

Then call `status` to see the connection's `state`. If they don't know the current password, it is
changed on the IBM i (`CHGPWD`, ACS, or the security administrator). A disabled profile (`CPF22E3`) or
an expired password (`CPF22E4`) needs the security administrator first, then deleting
`.mc/auth-blocked.json` before those steps.

### Sources the project does not have

The build report counts what the sources use that the project does not build (`externalCount`);
`plan` with `showExternal: true` lists them (`"CUSTSRV *SRVPGM": [targets using it]`): called programs,
bound service programs, files, data areas. When you need one of them (a called program's parameters, a file's record format,
a copybook's data structure), call `find_source` with those names, then `import_source`,
and read the copies under `.mc/sources/`. Import with `into: "repo"` only when the user wants to
change that object: it then becomes part of the build and is compiled into their library.

### Test data

Test data belongs in the test that needs it, not in MC: an RPGUnit test (SQLRPGLE) inserts its rows
in `setUp` and deletes them in `tearDown`, so every run starts from the same data and leaves nothing
behind. The rows live in the developer's current library (where MC builds), never in a production
or `protectedLibs` library:

```rpgle
**free
ctl-opt nomain;
/include qinclude,TESTCASE           // RPGUnit's prototypes (assert, aEqual, iEqual, ...)

dcl-proc setUp export;
  exec sql set option commit = *none, naming = *sys;
  exec sql delete from TABLE1 where COL1 = 'T01';     // unqualified: the current library first
  exec sql insert into TABLE1 (COL1, COL2, COL3)
           values ('T01', 'test row', 12.50);
end-proc;

dcl-proc tearDown export;
  exec sql delete from TABLE1 where COL1 = 'T01';
end-proc;

dcl-proc test_reads_the_row export;
  dcl-s total packed(9:2);
  exec sql select COL3 into :total from TABLE1 where COL1 = 'T01';
  iEqual(0 : sqlcode);
  assert(total = 12.50 : 'COL3 of the test row');
end-proc;
```

- Keep test keys apart from real ones (a prefix such as `T`), and delete by those keys only, never a
  whole table.
- Insert every column the program reads, with literal values written in the test. To start from
  real rows, read them with `sql` and `format: "inserts"` (also on a read-only connection), with
  `set` replacing personal data and the key (e.g. `{"COL1": "'T' || SUBSTR(COL1, 2)"}`): the
  statements in `.mc/results/` go into setUp as they are. To have real rows in the development library for a manual
  check, `copy_rows` brings them from a read-only connection.
- Build the test with the project like any other source and run it in a hook of its target, so
  every build runs it:

  ```yaml
  targets:
    curlib.TESTPGM1.srvpgm.sqlrpgle:     # the test service program (RUCRTRPG or the usual targets)
      after:
        - Cmd: RUCALLTST TSTPGM(*CURLIB/TESTPGM1)
  ```

  The build report's `tests` has each run as JSON: `target`, `suite`, `outcome` (`passed`,
  `failed`, `error`), `run`, `assertions`, `failures`, `errors` and, per failing test, `failed`:
  `{test, kind (failure | error), message, at, expected, actual}` where `at` is where it failed
  (`test_x (TESTPGM1->TESTPGM1:31)`) and `expected` / `actual` the values an assertion compared
  (when RPGUnit wrote them: `aEqual`, `iEqual`, ...). MC asks RUCALLTST for its XML (`XMLSTMF`, to a temporary
  file it removes) unless the hook sets its own. With an RPGUnit too old for `XMLSTMF`, `tests` has
  the counts only (`source: joblog`); the details are then in the RPGUNIT spooled file (`spool`
  with `file: RPGUNIT`). A failed run fails the target with `failedAt: tests` (unless the hook has
  `ignore: [CPF9897]`: then the target is `built` and only `tests` says they failed); the compile's
  own `errors` stay empty.

### Quick checks

Loop for logic changes (after the first-build check in "Edit–compile–fix loop": `status` and
`plan` shown to the user, who agreed): edit → `build` (changed files) → `call_program` without
`confirm`, show what it would run → `confirm: true` only if the user agrees → read the returned
parameters and messages. A fixed-length message (a data structure) is one `char`
parameter of its full length: build the string with the fields at their positions. An RPG `VARCHAR` (for example a
JSON text) is `{type: "varchar", length: <declared bytes, required>, prefix: 2|4, value: "..."}`: MC writes the length
prefix and reads back exactly the text the program left, trailing blanks included; a value longer than `length` is refused.
Omitting `value` passes blanks / zero in (every parameter is input and output). To check
what the program did to the data, give `checkRows` with a SELECT over the rows it works on and
their key: the answer's `rowChanges` replaces separate before / after queries.

### Green screens (5250)

Only for a display file program. Rows and the catalog: `sql`. A program's logic: `call_program`.
Do not open a 5250 session for those. To check a display file program the way a user sees it:

1. `screen_open` without `confirm`, show the user what it opens, then `confirm: true` (over SSH it waits
   for MC to start on the IBM i, so it can be a script's first call, and takes the build job's library list). MC signs on
   itself with the build connection's password: never ask for it, and if the sign-on fails, follow
   "Sign-on failures" above. Another hidden field on the sign-on display (a PASSCODE or token, e.g. a
   two-factor sign-on) is asked of the user in a password box before Enter. A hidden field on a later
   screen: `screen_send` with `ask: ["3"]`. Never ask the user to type a code or password in the chat.
   A sign-on refused after a code may be the code's: it does not block the password for builds. It is
   kept in `.mc/screen-code-refused.json`, and before another sign-on with a code MC checks the password
   alone over the host servers (right: IBM i's failure count starts again; wrong: blocked like any
   refusal). Without host servers (SSH only), the user signs on once in their own emulator and deletes
   that file.
2. The job has the user profile's library list, not the spec's: first type
   `CHGLIBL LIBL(...) CURLIB(...)` (the spec's, see `status`) on the command line (the field labelled
   `===>`), then `CALL PGM1`.
3. Read each screen from `screen_send`'s answer, fill fields by number, press keys. `busy` means the
   program is still working: call `screen` to wait. `input error` shows the message on the bottom
   line; the next `screen_send` resets it.
4. End the program, type `SIGNOFF`, then `screen_close`.

Every key runs as the user: ask them before options or commands that change or delete data. Tell the
user they can open `.mc/screen.txt` in VS Code to watch the screens as you go (a `--tool` / `--script` run with
no `--project`, in a repository it took as the project, writes it to `~/.mastercompiler/.mc/` instead).

### Db2 queries and objects

Big results, or ones the user wants to open or share (a spreadsheet, a report), go to a file:
`sql` with `format: "csv"` (or `json`, `md`), optionally `file: "name"`. Tell the user the path in
`.mc/results/`; read that file instead of running the query again.

Use MC's `sql` tool for data and catalog questions (columns of a table, rows, which objects use a
file): one `SELECT` / `VALUES` / `WITH` per call on a connection the driver opens read only, with
the spec's library list, so unqualified names resolve the way the programs see them. Without
`format`, results are capped (`maxRows` default 100, at most 1000; `maxColumns` default 40). With
`format`, the file has every column and exact values (`maxColumns` does not apply; `maxRows` default
1000, at most 10000); a read-only connection's `maxRows` caps both. It cannot change data; never try to work
around that. Handy catalog views: `QSYS2.SYSCOLUMNS2`, `QSYS2.SYSTABLES`, `QSYS2.SYSTABLEDEP`,
`QSYS2.OBJECT_STATISTICS`, `QSYS2.PROGRAM_INFO`, `QSYS2.SYSPARTITIONSTAT` (source members).

`find_object NAME *TYPE` lists every library holding an object, the one the library list resolves to
(`resolvesTo`) and your authority to each: check it before relying on an unqualified name.

Queries go through MC's `sql` tool. Do not use the Db2 for IBM i extension's tools or `db2` over
SSH for this work: they sign on separately, outside MC's sign-on guard, and a rejected password there
counts toward disabling the profile (`QMAXSIGN`) too.

## Long calls: keep the user informed

- Before a call that can take long (a `build` of many targets or with test hooks, `call_program`,
  `import_source` of a library, `copy_rows`), say what it runs and about how long it may take.
- A `build` that has not ended within its `wait` returns a `buildId`: tell the user the stage, the
  target and the command running and for how long, then call `build_status` with `wait` (up to
  120 s) and report again after each call. Do not go silent.
- When `forSeconds` keeps growing and the joblog does not move, call `whats_running` and tell the
  user what the job waits on (`MSGW` and the message, `LCKW` and who holds the lock). Offer `cancel`;
  stop it only after they agree. Stopping the call in VS Code leaves the build running on the IBM i.
- Hooks that may hang (a test run, a CALL, a CPYF on a busy file) get a `timeout:`; see "Hooks that
  hang" above.

## Edit–compile–fix loop

With the MCP server: edit, then `build` with `files` (or `since`), read each failed target's errors,
fix, repeat. Before the first `build` of a session, call `status` and `plan` and show the user the
current library and the targets; build only once they agree. A build creates the objects in the
current library; it fails a target before compiling when that program can change a file that
resolves to a `protectedLibs` library. `call_program` and `copy_rows` refuse those libraries.

From the command line (a person's terminal or CI, with `.env`):

1. Edit sources in a local checkout.
2. Build with the sources where the IBM i compiles from:
   - remote: `java -jar MC.jar -f build.yaml --push /home/USER/build --since HEAD --json report.json`
   - on the IBM i (sources already in the IFS): `java -jar MC.jar -f build.yaml --since HEAD --json report.json`
3. Exit code `0` → done. `1` → read every `failed` target's `errors` with severity
   `>= 20` (use `-k` so one run shows them all), fix those lines, repeat. Use `joblog` when `errors` is empty (for
   example a binding or authority failure rather than a compile error).

## Gotchas

- **`-c` deletes every spec target that exists at the end, including objects that
  were already in the library before the build.** Before using it in a shared
  library, check that no existing object has a target's name, or build into a
  scratch library.
- DDS targets compile from source members; MC migrates the stream file to a member
  first, so their errors name the member (`LIB/QDSPFSRC(NAME)`).
- Objects of types without `REPLACE` (PF, LF, DTAARA, DTAQ, MSGF) are deleted and re-created
  when they already exist, which drops PF data; the report's `warning` says so. SQL tables are
  never dropped (use `CREATE OR REPLACE TABLE`, which keeps the rows; a plain `CREATE TABLE`
  fails when it exists), and an existing binding directory is kept (its `ADDBNDDIRE` hooks still run).
