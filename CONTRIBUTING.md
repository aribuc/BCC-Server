# 🛠️ Contributing

## Building

| Part | What you need | Command |
|---|---|---|
| Server (`platform/server`) | Python 3.13 | Tests: `python -m pytest` (GitHub runs them on every change) |
| Websites (`platform/web`) | Node.js 22 | `npm install && npm run build`, tests: `npm test` |
| Android apps (`gallerie`, `platform/android`, `platform/calendar-android`, `platform/store-android`) | JDK 21, Android SDK 36 | `./gradlew assembleRelease testDebugUnitTest` |
| MediaSorter (`mediasorter`) | Rust, on Windows also the Visual Studio Build Tools (C++) | `cargo build --release` |
| BCC-Sync (`platform/windows`) | .NET SDK, NSIS | see `.github/workflows/bcc-sync.yml` |

Android needs the path to the SDK in `local.properties` (template: `local.properties.example`).

MediaSorter on Linux:
- Tests: `cargo test --features ort/load-dynamic --lib --test colors`. Two tests need `onnxruntime.dll` and fail here.
- Looking at it without a window: `MS_HARNESS=script.txt MS_HARNESS_THEME=dark target/debug/media-sorter <folder>` takes screenshots
  (commands in `src/harness.rs`).

## Trying it out

`testserver/` holds a complete test server for your own PC, with websites, the AI eraser and a test phone that cannot reach
your home network: [`testserver/README.md`](testserver/README.md).

The workflow “Server-Stick” on GitHub builds the installation stick and uses it to set up virtual computers from start to finish.

## Rules

- Everything personal is end-to-end encrypted, without a back door ([encryption](platform/docs/encryption.md)).
- Open nothing to the internet.
- No fixed addresses: the server finds its own address (`platform/deploy/net.sh`), the apps ask for it when you sign in.
  `192.168.178.89` in the files is a placeholder that the setup replaces.
- It must be possible to run `platform/deploy/install.sh` again at any time.
- Everything is in English: documents, code comments, commit messages and the texts in the programs. A few folder names on the server (“Familie”, “Galerie”,
  “Handy-Backup”) are German, because all programs and existing servers rely on them. Please never rename them.
- Only add code, symbols, pictures or models whose licence allows it, and name them in [`THIRD_PARTY.md`](THIRD_PARTY.md).
- Shell scripts use LF.

Connecting your own apps: [`platform/docs/own-apps.md`](platform/docs/own-apps.md)

## Security checks

GitHub checks the code by itself: CodeQL on every change and once a week, Dependabot for known holes in libraries, and a search for secrets that
were committed by mistake. The results are under “Security and quality” (only for people with write access).

- **A real hole:** fix it, with a test if possible. The alert closes by itself after the next run.
- **A false alarm:** dismiss it with a reason, so that new alerts stand out.
- **A pull request from Dependabot:** merge it when the workflow “Tests” is green. It tests the server, the setup and the websites, not the apps.

## Releasing a server update

The servers only accept updates that are signed with the owner's key. It is only on the owner's computer, never on GitHub.

1. **Once:** `bash platform/deploy/update-release.sh key`, then commit `platform/deploy/update-signers`. Copy the key to a USB stick:
   without it, servers that are already set up get no more updates.
2. Push everything and wait for the workflow “Server-Stick” on GitHub.
3. `bash platform/deploy/update-release.sh test "What is new"` offers it to test servers only. A test server is any server that has the file
   `/etc/bcc/update-test` (`sudo touch /etc/bcc/update-test`).
4. If it works there: `bash platform/deploy/update-release.sh all` releases exactly this package to everybody.

So that going back always works, an update may only add to the database (new tables and columns), never rename or delete anything. The process is in
`platform/deploy/bcc-dev` (`cmd_update_check`, `job_update`), the tests are in `platform/server/tests/test_updates.py`.
