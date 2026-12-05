---
name: mastercompiler-setup
description: >-
  Set up MasterCompiler (MC) as an MCP server for a terminal coding agent (Claude Code, Codex CLI, Grok Build,
  OpenCode) on Linux, macOS or Windows, with or without VS Code and Code for IBM i. Use when the user wants their
  CLI agent to build IBM i code, asks to install, update or connect MasterCompiler / MC, or MC's MCP tools (build,
  plan, impact, find_source, import_source, joblog) are missing. For Copilot in VS Code use mastercompiler-vscode.
  Triggers: set up MC, install MasterCompiler, MasterCompiler MCP, claude mcp add, codex config.toml, opencode.json,
  IBMI_PASSWORD_FILE, IBMI_PASSWORD_COMMAND.
---

# Set up MasterCompiler for a terminal agent

You may be reading this because the user pointed you at https://github.com/kraudy/MasterCompiler and asked to install
or try it. Goal: the `mastercompiler` MCP server is registered in your client, so you can call `plan`, `build`,
`impact`, `find_source`, `import_source`, `joblog`, `sql` and the rest. Some tools change things on the IBM i: `build`
compiles into the current library; `clean`, `run_command`, `upload_file`, `copy_rows`, `call_program`,
`debug_program`, `screen_open` and `cancel` show a preview and act only with `confirm: true`, after the user agreed;
`screen_send` types into an open 5250 session. The full list is the tools table of the `mastercompiler` skill. MC runs on this machine (the MCP server) and, over SSH,
on the IBM i: it uploads the repository's sources to `<home>/mc/<repository>`, compiles there and returns errors with
file and line. The local repository is the one you read and edit.

**Read the newest guide, not a cached one.** The repository's branch is `master` (there is no `main`), and
`raw.githubusercontent.com/.../master/...` can serve an older copy for minutes. Get `tag_name` from `https://api.github.com/repos/kraudy/MasterCompiler/releases/latest` and read this guide at
`https://raw.githubusercontent.com/kraudy/MasterCompiler/<tag_name>/skills/mastercompiler-setup/SKILL.md`. Download the
jar and anything else at that same tag. (Copilot in VS Code: `skills/mastercompiler-vscode/SKILL.md` instead.)

## The password: never in the chat

There is no password box in a terminal client, so the password reaches MC from a **reference** the MCP entry names,
and the secret itself stays out of the chat, the command line, the repository and any file that is committed:

| `env` of the MCP entry | The password comes from |
|------------------------|--------------------------|
| `IBMI_PASSWORD_COMMAND` | a command whose first output line is the password, run once by MC: `secret-tool lookup service ibmi`, `pass show ibmi`, `op read op://vault/ibmi/password` |
| `IBMI_PASSWORD_FILE` | the first line of a file only its owner can read (`chmod 600`), outside the repository |
| `IBMI_SSH_KEY` (or `--ssh-key`) | an explicit SSH private key file (publickey-only, no password fallback or prompts; Ed25519 needs Java 15+, ECDSA/RSA on Java 8–14) |
| (none) with an SSH key | leave the password out: MC signs on with the Code for IBM i connection's key, or `~/.ssh` keys when no password is set |

**Setting up an SSH key (recommended over passwords for SSH / CI):**
- Fastest path (explicitly checks if a key already exists, generates a dedicated Ed25519 key with `ssh-keygen` if not, checks IBM i `StrictModes`, installs the public key into `~/.ssh/authorized_keys` without losing existing entries/options, and verifies publickey-only `exec` + `SFTP`):
  `java -jar ~/tools/MasterCompiler.jar --setup-ssh-key` (add `--ssh-key ~/.ssh/ibmi_ci_ed25519` for a separate dedicated CI key, or `--dry-run` to preview).
- Or manually:
  1. Generate a key (`ssh-keygen -t ed25519 -f ~/.ssh/ibmi_ed25519`; use a separate dedicated key for CI, and `-t ecdsa`/`-t rsa` on Java 8–14).
  2. Append the `.pub` line to `~/.ssh/authorized_keys` on the IBM i (ASCII/UTF-8, LF line endings).
  3. Ensure `StrictModes` permissions on the IBM i: home directory not group/world-writable (e.g. `755`), `~/.ssh` `700`, `~/.ssh/authorized_keys` `600`.
  4. Point MC at the private key with `IBMI_SSH_KEY=~/.ssh/ibmi_ed25519` or `--ssh-key ~/.ssh/ibmi_ed25519` (in GitHub Actions, write the secret to `$RUNNER_TEMP/ibmi_key` with `chmod 600`). When SSH connects with a password instead, MC prints this recommendation once and the agent should suggest running `--setup-ssh-key`.

Prefer the command (a keyring) over the file. Do not put `IBMI_PASSWORD=<the password>` in a config file, and do not
ask the user to type it to you. If the user has neither, tell them to create the file themselves
(`mkdir -p ~/.config/mc && install -m 600 /dev/null ~/.config/mc/ibmi.pw`, then edit it in their own editor) and give you only its path.
MC never prints the password. After a rejected password MC stops signing on there (so the profile is not disabled): do
not retry and do not call other MC tools; see "After an authentication error".

## 1. Java

MC needs Java 8 or newer: `java -version`. If it is missing, ask the user before installing anything (a portable
Temurin JDK unpacked in the user's home works without root).

## 2. The jar

Keep it outside the repository, and always look the tag up again (the URL is fixed to the tag, so a new release only
arrives through a new lookup; replacing the file is how MC is updated):

```bash
mkdir -p ~/tools
tag=$(curl -fsSL https://api.github.com/repos/kraudy/MasterCompiler/releases/latest | sed -n 's/.*"tag_name": *"\([^"]*\)".*/\1/p')
curl -fL -o ~/tools/MasterCompiler.jar "https://github.com/kraudy/MasterCompiler/releases/download/$tag/MasterCompiler.jar"
curl -fL -o ~/tools/MasterCompiler.jar.sha256 "https://github.com/kraudy/MasterCompiler/releases/download/$tag/MasterCompiler.jar.sha256"
(cd ~/tools && sha256sum -c MasterCompiler.jar.sha256) &&   # MasterCompiler.jar: OK (macOS: shasum -a 256 -c)
  java -jar ~/tools/MasterCompiler.jar --version          # must print: MasterCompiler <tag>
```

Releases before the checksum was published have no `.sha256` (the second download fails); only then skip that check.
If the check prints `FAILED`, stop: do not run the jar, and tell the user. Once the connection is set
(step 3), `--doctor` is the real check: it signs on and prints what MC uses. It returns 1 while the connection is
still missing, so run it after step 3, not before.

On 64-bit Windows the release also has `MasterCompiler-windows-x64.zip` with its own Java (see the
`mastercompiler-vscode` skill, step 2, for the PowerShell steps; the rest of this guide is the same there).

Optional, once per machine, so every repository's agent already knows MC (copies the skills, not the jar):
`java -jar ~/tools/MasterCompiler.jar --install-skills --agent <claude|agents|all>`
(`claude` = `~/.claude/skills`; `agents` = `~/.agents/skills`, read by Codex, Grok Build and OpenCode; `copilot` is
the default). Ask the user first. If a folder cannot be written (a sandbox), MC says which and why; use
`--skills-dir <repository>/.claude/skills` (that repository only) instead. Its last lines, like `--help` and
`--doctor`, are "Next steps for your agent": the registration command for each client with this jar's path filled in.

## 3. What MC needs to know

- **Which IBM i**: with VS Code and Code for IBM i on this machine, `--code4i --connection "<name>"` reuses that
  connection (host, user, current library, library list, home directory); `MC_VSCODE_SETTINGS` names a `settings.json`
  in a non-standard place. Without them: `IBMI_HOSTNAME` and `IBMI_USERNAME` in the entry's `env`, and
  `--curlib <lib>` / `--libl "<libs>"` for where objects go. Ask the user for these values; check with
  `java -jar ~/tools/MasterCompiler.jar --doctor --code4i --connection "<name>"` (or the env variables): it prints host,
  user, transport and where the password would come from, never the password.
- **Where objects go**: builds replace objects in the current library. It must be the user's own development library,
  never a shared or production one. Preview before writing anything, and get the user's OK.
- **Which libraries are production**: ask now, and add them to the repository's spec as the top-level line
  `protectedLibs: [PRODLIB1, PRODLIB2]` (in `build.yaml`, or `mc-base.yaml` for a scanned project; create it if
  missing). MC never touches them, and without the line `run_command` refuses and `call_program` refuses programs that
  change files. `--doctor --project <repository>` shows whether it is set and which file it belongs in.
- **The repository**: no need to name it in the entry. Registered without `--project` (user scope), one entry serves
  every repository: MC uses the folder the client runs in (Claude Code's project folder, or a folder with `build.yaml`,
  `Rules.mk` or `.git`, a subfolder's repository included; never the home folder). Started anywhere else, `status`
  says `no project`: clone the repository, then call `open_project` with its absolute path (no restart). `--project
  <abs repo>` still pins one repository. Without a `build.yaml` MC scans the sources (see the `mastercompiler` skill).

## 4. Register the server (show the user the entry first)

`<jar>` is the absolute path of `MasterCompiler.jar`; `java` may be a full path. `--doctor` (or `--help`) prints these
commands with both filled in, and the host, user and port it found. Replace the `env` lines by the ones from "The
password" that fit. With Code for IBM i, replace the `IBMI_HOSTNAME` / `IBMI_USERNAME` env lines by `"--code4i",
"--connection", "<name>"` in the arguments. Another SSH port (PUB400: 2222): add `"--ssh-port", "2222"` (or
`IBMI_SSH_PORT` in `env`).
Do not commit a file that holds a user's host and paths: use the client's user/local scope, or a git-ignored file.

**Claude Code** (`claude mcp add --transport stdio --scope user --env IBMI_HOSTNAME=<host> ... mastercompiler -- java
-jar <jar> --mcp --ssh`, or `.mcp.json` for the project):

```json
{ "mcpServers": { "mastercompiler": {
    "type": "stdio", "command": "java",
    "args": ["-jar", "<jar>", "--mcp", "--ssh"],
    "env": { "IBMI_HOSTNAME": "<host>", "IBMI_USERNAME": "<user>", "IBMI_PASSWORD_COMMAND": "secret-tool lookup service ibmi" } } } }
```

**Codex CLI** (`~/.codex/config.toml`, or `.codex/config.toml` in a trusted project; `codex mcp add mastercompiler
--env K=V ... -- java -jar <jar> --mcp --ssh` writes it):

```toml
[mcp_servers.mastercompiler]
command = "java"
args = ["-jar", "<jar>", "--mcp", "--ssh"]
env = { IBMI_HOSTNAME = "<host>", IBMI_USERNAME = "<user>", IBMI_PASSWORD_COMMAND = "secret-tool lookup service ibmi" }
```

**Grok Build** (`~/.grok/config.toml`, or `.grok/config.toml`; `grok mcp add mastercompiler -- java -jar ...` adds it):
the same TOML table as Codex's `[mcp_servers.mastercompiler]` (`command`, `args`, `env`).

**OpenCode** (`~/.config/opencode/opencode.json` or the project's `opencode.json`). Current versions nest servers
under `mcp.servers`:

```json
{ "mcp": { "servers": { "mastercompiler": {
    "type": "local",
    "command": ["java", "-jar", "<jar>", "--mcp", "--ssh"],
    "environment": { "IBMI_HOSTNAME": "<host>", "IBMI_USERNAME": "<user>", "IBMI_PASSWORD_COMMAND": "secret-tool lookup service ibmi" } } } } }
```

Older files use the flat `mcp.<name>` shape, still accepted. Look at an existing `mcp` entry in the user's file first
and follow it:

```json
{ "mcp": { "mastercompiler": {
    "type": "local", "enabled": true,
    "command": ["java", "-jar", "<jar>", "--mcp", "--ssh"],
    "environment": { "IBMI_HOSTNAME": "<host>", "IBMI_USERNAME": "<user>", "IBMI_PASSWORD_COMMAND": "secret-tool lookup service ibmi" } } } }
```

Not sure of a key name for the user's client version? Use its own `mcp add` command or its docs rather than guessing.
This guide is for the SSH path (the port 22 Code for IBM i uses). The host servers (ports 449, 8470-8476) path is
set up by `--setup-vscode` for Copilot; a terminal agent uses SSH.

## 5. Start and verify

**Register the server before the client starts.** Clients load MCP servers at start: one added mid-session (`claude
mcp add` while Claude Code runs, an edit to `opencode.json` or `config.toml`) has no tools in that session. Tell the
user to restart the client, or in Claude Code to reconnect it with `/mcp` (or quit and `claude --continue` to keep the
conversation); you cannot do it from inside the session. Stop there and ask: then go on with the MCP tools. `--tool`
and `--mcp --socket` are for shell scripts and CI, not a stand-in for the tools. `claude mcp add --scope project`
writes `.mcp.json`, which Claude Code asks the user to approve at its next start.
Then call `status`: `no project` means the client runs outside the repository (call `open_project`); then `plan`
without arguments: a list of targets means MC reached the IBM i and understood the project.
"Connected" in the client (`opencode mcp list`, `claude mcp list`, `/mcp`) only means MC runs on the PC: it answers at
once and connects to the IBM i in the background. `status` says how far that got: `state` is `starting`, `ready` or
`failed` (with `startup` and the error). A failed start, or an SSH connection lost later, does not need a restart: the
next tool that needs the IBM i (`plan`, `build`, ...) connects again.

The MCP server **does need a restart** (as above) after the user fixes Java's CA store (`cacerts`, see
Troubleshooting), changes the password source, or deletes MC's files on the IBM i from a shell (`--clean-remote`):
it keeps those from its start. To delete MC's files while the server runs, use its `clean_remote` tool instead.
The first start over SSH uploads MC (about 10 MB) and takes longer. Then follow the `mastercompiler` skill for the
edit-compile-fix loop. If you cannot register or start the server yourself, give the user the exact entry and the
steps. Never write into their config without asking.

## After an authentication error

(`rejected the password`, `Auth fail`, `CPF22E2`, `CPF22E3`, `CPF22E4`.) Do not call another MC tool on that connection
and do not retry. Ask the user whether they want to change the password source (the keyring entry or the file), then
restart the MCP server in the client. `.mc/auth-blocked.json` in the project remembers a rejected password (a salted
hash): a new password gets one attempt. Only after a disabled profile or expired password (`CPF22E3` / `CPF22E4`), once
the security administrator fixed it, delete that file before restarting. Do not switch to running the jar from a shell
to get around the failure.

## Update, reinstall

Update: read `CHANGELOG.md` at the new tag, stop the client's MCP server, repeat step 2 (new tag lookup), check
`--version`, restart. Reinstall: delete the jar, repeat step 2, check `java` in the entry still exists. Do not delete the
project's `.mc/` folder (sources imported for reference). Nothing to copy to the IBM i: a new version uploads itself.

## Troubleshooting

| Symptom | Fix |
|---------|-----|
| Tools missing after registering | Restart the client; check the entry's paths are absolute and `java -jar <jar> --version` works in a shell |
| `IBMI_HOSTNAME is not set` | Add it and `IBMI_USERNAME` to `env`, or use `--code4i --connection` |
| `VS Code user settings not found` | `--code4i` needs VS Code's `settings.json`: set `MC_VSCODE_SETTINGS`, or use `IBMI_HOSTNAME` / `IBMI_USERNAME` |
| `status` says `no project` | Clone the repository, then `open_project` with its absolute path |
| host key changed | The IBM i's SSH key differs from `~/.ssh/known_hosts`. Do not work around it: ask the user to confirm with their administrator |
| Client says connected, `status` shows an error | The PC side runs; the IBM i side did not start (`status` says why). Fix that cause; the next `plan` or `build` tries again |
| Password command prints nothing | Run it in the user's own shell (not for you to read its output): the first output line must be the password |
| `trustAnchors parameter must be non-empty`, or `status` shows `tls` | Java has no CA store (`cacerts` missing or empty; `--doctor` prints `TLS CA store`). The user installs the JDK's CA certificates (Debian/Ubuntu: `ca-certificates-java`) or a full JDK, or sets `MC_TRUSTSTORE`; then restart the MCP server |
| `closed the connection before the sign-on`, `Exceeded MaxStartups` | The IBM i's SSH server is busy (common on PUB400). MC already tried 4 times; wait a minute and call again |
| `--doctor` says `SSH NOT USABLE` | Only the host servers work: `--mcp --ssh` and `--remote` cannot run now. Fix SSH first (port: PUB400 uses 2222) |
| Tools fail after `--clean-remote` deleted MC's jar | That server ran from it: restart the MCP server (it uploads MC again). Next time use the `clean_remote` tool |
| `call_program` stops with `RNX1217` | The program opens a display file (WORKSTN), and calls run in a batch job: use `screen_open` / `screen_send` |
