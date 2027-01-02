# AI Agent Guidelines

This file contains instructions for AI agents (and human developers) working on the **Filemat** repository.
Please adhere strictly to these guidelines to maintain code quality and consistency.

## Project description
This repository contains the frontend and backend of a file manager web application.
Features: user auth, file permissions, public file sharing

## Project Structure
- **server/**: Backend (Kotlin, Spring Boot, Gradle).
- **web/**: Frontend (SvelteKit, TypeScript, Tailwind, Vite, NPM).
- **utilities/**: Build/Maintenance scripts.

## Build, Lint, and Test Commands

"Run tests" means all three: the server tests on Windows, the server tests on Linux, and the web tests.

### Server (Kotlin/Spring Boot)
Working Directory: `./server` (on Windows use `.\gradlew.bat`, and set env vars in PowerShell with `$env:FM_DEV_MODE = "true"`)
- **Build**: `./gradlew build`. `bootJar` also builds `../web` with the installed npm and puts it in the JAR; `-PskipWeb` leaves it out.
- **Windows zips**: `.\gradlew.bat windowsDist -PreleaseVersion=1.2.3` builds x64 and arm64 (`windowsDistX64` or `windowsDistArm64` for one). Windows only; downloads the pinned FFmpeg builds and Temurin JDKs for jlink.
- **Run Tests**: `./gradlew test`
- **Run Single Test**: `./gradlew test --tests "package.ClassName"`
- **Run Single Test Method**: `./gradlew test --tests "package.ClassName.methodName"`
- **Format/Lint**: The project seems to rely on standard IntelliJ/EditorConfig formatting.
  - *Note: Ensure you respect the `.editorconfig` (4 spaces indent).*

### Web (SvelteKit/TypeScript)
Working Directory: `./web`
- **Install Dependencies**: `npm install`
- **Dev Server**: `npm run dev`
- **Build**: `npm run build`
- **Type Check**: `npm run check` (Runs `svelte-check`)
- **Unit Tests**: `npm test` (Vitest, `*.test.ts` next to the code)
- **Watch Checks**: `npm run check:watch`

### Running the app yourself (agents)
The default ports, 8080 (server) and 5173 (web dev server), are reserved for the user's own runtime. When an agent starts the app, it uses other ports:
- **Server**: port 8090, via `SERVER_PORT`, and `FM_DATA_DIR` set to a temporary folder. On Windows: `$env:SERVER_PORT = "8090"; $env:FM_DATA_DIR = "$env:TEMP\fm-agent\data"; .\gradlew.bat bootRun -PskipWeb`. On Linux and WSL: `SERVER_PORT=8090 FM_DATA_DIR=/tmp/fm-agent/data ./gradlew bootRun -PskipWeb`
- **Web**: port 5174, with its API proxy pointed at that server: `FM_DEV_BACKEND=http://localhost:8090 npm run dev -- --port 5174 --strictPort`

The default data folders, `/var/lib/filemat` (Linux, WSL) and `%LOCALAPPDATA%\Filemat` (Windows), hold the user's own database. Agents never use them:
- Every Filemat an agent starts (bootRun, a JAR, a release, a Windows zip, a script) gets `FM_DATA_DIR` pointing to a new temporary folder. No exceptions for "quick" runs.
- A build too old to read `FM_DATA_DIR` runs only where the default folder isn't the user's: a VM, or a private mount namespace with a temporary folder mounted over it (`unshare -rm bash -c "mount --bind <temp>/data /var/lib/filemat && ..."`). Otherwise don't run it.
- Never set up, log in to, migrate, reset, repair or baseline (Flyway), copy over, move or delete the database in a default folder. Reading it to diagnose a problem is fine, opened read-only.
- Remove the temporary data folder when done. The one exception is the agent's own dev instance for UI checks, which keeps `%TEMP%\fm-agent` (`/tmp/fm-agent` on Linux) between sessions so it doesn't need setting up again.

**UI changes are checked by eye.** After changing anything the user sees, open it in the running agent instance and look at a screenshot before calling it done. Check every state the change adds, such as checked and unchecked, or empty and filled. `npm run check` and tests don't show layout, spacing or wording.

While a server or web dev server the agent started itself is running, every message ends with `backend running` or `frontend running` (both lines if both are running).

### Dev server protocol (HTTP or HTTPS)
`npm run dev` asks once in the terminal how to serve (`web/devProtocol.ts`): HTTP, trusted HTTPS (mkcert installs a local certificate authority; the system asks for permission once), or untrusted HTTPS (self-signed: browser warning, no service worker). No answer in 2 minutes keeps HTTP. The answer is saved in `web/.dev-protocol` (git-ignored); `npm run dev:choose` asks again; `--mode http|trusted|untrusted` picks one for a single run. Without a terminal (agents, scripts) it never asks.
- Agents use HTTP, or `--mode untrusted` when HTTPS itself is under test. Never `trusted`: it changes the system's trust store.
- Behind HTTPS, the server stays on HTTP and gets `X-Forwarded-Proto: https` from Vite. Start it with `FM_TRUSTED_PROXIES=127.0.0.1,::1` so it believes that (Vite may connect over IPv6), or login cookies lack `Secure`.
- `http://localhost` is already a secure context (service workers run). HTTPS matters for other devices (`npm run dev -- --host`) and for testing `Secure` cookies.

## Code Style & Conventions

### General
- **Indentation**: 4 spaces (enforced by `.editorconfig`).
- **Line Endings**: LF.

### TypeScript / Svelte (Frontend)
- **Semicolons**: **NO semicolons** at the end of statements.
- **Quotes**: Prefer **backticks** (`) for strings, even if they don't contain variables.
- **Imports**:
  - Use absolute paths or aliases where configured (e.g., `$lib`).
  - Double quotes `"` are generally used for import paths.
- **Typing**: Strict TypeScript. Use interfaces/types defined in `$lib/types` or local `types.ts` files.
- **UI Framework**: Svelte 5 (Runes). Use `stateObjects` for complex state.
- **Styling**: Tailwind CSS v4. Use utility classes.

### Kotlin (Backend)
- **Style**: Standard Kotlin conventions.
- **Classes**: Open classes where necessary for Spring/CGLIB (e.g., `@Transactional`).
- **Nullability**: Leverage Kotlin's null safety. Avoid `!!`.
- **Migration**: Flyway migrations in `db.migration`. Java-based migrations extend `BaseJavaMigration`.
- **Data**: Spring Data JDBC / SQLite.
- **Convention**: Stored indexes of files that permissions are tied to are called "entities"

## Error Handling
- **Frontend**:
  - Use `handleErr` or `handleException` from `$lib/code/util/codeUtil.svelte` for unified error reporting/notifications.
  - Check `response.failed`, `status.notFound`, `status.serverDown` properties from `safeFetch` results.
- **Backend**:
  - Use standard Spring Boot exception handling (`@ExceptionHandler` or `ResponseStatusException`).\

---

## Project information

- Windows user docs: `docs/windows.md`.

### Frontend

- Icons have individual files in `$lib/component/icons`.