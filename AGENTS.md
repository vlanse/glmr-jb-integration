# AGENTS.md

"GLMR Bridge" (id `dev.vlanse.glmr.bridge`) is a JetBrains IDE plugin that lets [GLMR](https://github.com/vlanse/glmr) open GitLab merge requests in the IDE.
It has no UI and no settings: it adds one loopback endpoint to the IDE built-in server, which hands the request over to the IDE's bundled GitLab plugin — everything comes as request parameters. GLMR embeds the built zip and serves it as a plugin repository.

The contract for users is in [README.md](README.md). This file is for agents: commands, layout, rules, build gotchas, how the IDE side works, how to verify.

## Commands

```sh
JAVA_HOME=<IDE>/Contents/jbr/Contents/Home ./gradlew buildPlugin   # build/distributions/glmr-jb-integration-<version>.zip
```

- There is no system JDK and no Gradle on the dev machine: use the JBR of the installed IDE as `JAVA_HOME` (it has `javac`). The Gradle wrapper is committed on purpose — do not ignore `gradle/wrapper/`.
- The platform is the locally installed IDE (`local(...)` in `build.gradle.kts`); change the path there when another IDE is the target.
- There are no tests: verification runs against the running IDE, see [Verifying](#verifying).
- Bump `version` in `build.gradle.kts` for every change: GLMR identifies the zip by name and version.

## Layout

- `build.gradle.kts`, `settings.gradle.kts`, `gradle.properties` — the build; `pluginConfiguration` patches `version` and `since-build` into the descriptor.
- `src/main/resources/META-INF/plugin.xml` — the descriptor: id, vendor, dependencies, the notification group, the HTTP handler.
- `src/main/resources/META-INF/pluginIcon.svg` — the icon; it is picked up by this name (a dark variant would be `pluginIcon_dark.svg`).
- `src/main/java/dev/vlanse/glmr/bridge/GlmrBridgeService.java` — the HTTP handler: routing, parameters, status codes, bringing the IDE to the front, notifications.
- `src/main/java/dev/vlanse/glmr/bridge/GitLabBridge.java` — the reflection into the GitLab plugin: method lookup, the action proxy, checkout modes.
- `src/main/java/dev/vlanse/glmr/bridge/Projects.java` — finding an open project by path and opening a project that is not open yet.

## Design rules

- Cross-IDE and not tied to an IDE version: no compile-time dependency on the GitLab plugin and no product-specific code. The GitLab plugin is reached only through reflection by method name; a missing method answers `422`, it never breaks loading.
- No settings, no state, no UI: every call is self-contained and takes everything from the request.
- The plugin must stay dynamic: register only dynamic extension points (`httpRequestHandler`, `notificationGroup` and `jbProtocolCommand` are; tool windows, application services and listeners are not). It is installed and updated without an IDE restart.
- Never block the Netty thread in `execute`: schedule and answer. Anything interactive (dialogs) happens on the IDE's terms after the response.
- Keep it loopback-only and harmless to trigger: no endpoints that change files or run commands.
- The plugin id and the vendor are final: another id is another plugin for the IDE.

## Build gotchas

- `plugin.xml` must depend on a platform module (`com.intellij.modules.platform`). Without it the IDE treats the plugin as "legacy … compatible only with IntelliJ IDEA" and does not load it in GoLand and the other IDEs.
- `local(...)` needs the repository `intellijPlatform { localPlatformArtifacts() }`, otherwise Gradle looks for `localIde:<code>:<version>` in Maven.
- `org.jetbrains.ide.RestService` lives in the platform module `intellij.platform.builtInServer.impl`, which is not among a plugin's transitive dependencies: declare `bundledModule("intellij.platform.builtInServer.impl")`.
- `instrumentCode = false`: instrumentation needs `java-compiler-ant-tasks` from an external repository, and the plugin has no GUI forms.
- Kotlin API renames seen in GoLand 2026.3.2: `ModalityState.anyModality()` became `any()`; use `ModalityState.defaultModalityState()`, which exists everywhere. `ReadAction.compute` is deprecated: use `ApplicationManager.getApplication().runReadAction(Computable)`.
- The classes are compiled with `--release 17`; no Kotlin stdlib is bundled.
- GoLand 2026.3.2 keeps `product-info.json` in `Contents/Resources/` (earlier layouts had it directly in `Contents/`); IntelliJ Platform Gradle Plugin 2.20.1 looks in both.
- `Notification` has no `notify()` without arguments. From Java, `notification.notify()` compiles but binds to `Object.notify()` and fails at runtime with `IllegalMonitorStateException: current thread is not owner`. Use `Notifications.Bus.notify(notification)` for a notification without a project.
- The artifact is `build/distributions/glmr-jb-integration-<version>.zip` (about 16 KB): `glmr-jb-integration/lib/glmr-jb-integration-<version>.jar` with the descriptor, the icon and the classes. "Install Plugin from Disk" extracts it to `~/Library/Application Support/JetBrains/<IDE><version>/plugins/glmr-jb-integration/` on macOS.

## How the IDE side works

Verified in GoLand 2026.3 unless stated otherwise.

- **Built-in server.** It listens on `127.0.0.1:63342`, on the next free port when that is taken, so callers probe a range. Loopback hosts (`localhost`, `127.0.0.1`) are accepted. `GET /api/about` names the IDE and its build.
- **`RestService`.** `getServiceName()` names the service, `execute(QueryStringDecoder, FullHttpRequest, ChannelHandlerContext)` handles `/api/<service>/…`; a returned string becomes HTTP 400 with that text. The service name `glmr` covers `/api/glmr/*`, the handler routes by path.
- **GitLab plugin** (`org.jetbrains.plugins.gitlab`, bundled with the paid IDEs; source: [JetBrains/intellij-community, plugins/gitlab](https://github.com/JetBrains/intellij-community/tree/master/plugins/gitlab)). Its classes are public but marked `@ApiStatus.Internal`, and their JVM names are mangled (`name-HASH$module`), so methods are looked up by name or name prefix. Used:
  - `org.jetbrains.plugins.gitlab.mergerequest.ui.GitLabProjectViewModel` (a project service): `activateAndAwaitProject(preferredProjectAndAccount = null, mappingTimeout = 1 min, action)` activates the Merge Requests tool window and runs the action once the project is connected to GitLab. Its synthetic `…$default(GitLabProjectViewModel, Pair, long, Function1, int, Object)` is `public static`; the bridge calls it so that the default arguments do not matter.
  - `org.jetbrains.plugins.gitlab.mergerequest.ui.GitLabConnectedProjectViewModel`: `openMergeRequestInfoAndDiff(String)` (fallback: `openMergeRequestDetails(String, place, boolean)` and `openMergeRequestTimeline(String, boolean)` on the EDT), `checkoutMergeRequest(String)`, `checkoutMergeRequestInNewWorktree(String)`, `isCheckedOut(String)` and `getCanCheckoutInNewWorktree()`. The iid is the plain number as a string.
  - The GitLab plugin has no external entry point of its own — no protocol command, no URL handler — which is why this plugin exists.
- **Checkout is done by the IDE**: `git fetch`, then the branch is checked out or a worktree is added under `<IDE system directory>/tmp/reviewWorktrees/<project>_MR_<iid>`, which the IDE opens as a project with the merge request shown by its own callback. When the branch is already checked out in another worktree, the IDE asks what to do. `isCheckedOut` follows the IDE's repository state and lags a few seconds behind a branch switch made by git outside the IDE.
- **Opening a project** (since 0.1.8). `ProjectUtil.openOrImport(Path, Project, boolean)` (static) opens a directory — including one that is not a project yet: the IDE shows its trust dialog and creates `.idea`. Do not use `openProject(String, Project, boolean)` for that: in GoLand 2026.3.2 it is an instance method of the Kotlin object `ProjectUtil.INSTANCE`, it needs an existing project and fails with "Cannot load … DotIdeaProjectStoreDescriptor … The file does not exist" on a plain directory; the bridge keeps it only as a fallback for older IDEs. The call runs on the EDT; the HTTP response is sent before it. An untrusted project answers "Project is not trusted, aborting" in the log and returns null. The GitLab plugin connects to an already known project in about 5 s and to a project opened for the first time in about a minute; `activateAndAwaitProject` waits for it.
- **Bringing the IDE to the front on macOS.** In-process `requestForeground` and `toFront` do not activate a background app; the bridge runs `open -a <IDE>.app` (LaunchServices) instead, taking the app path from `PathManager.getHomePath()`.
- **Project tabs.** A project opened through the OS gets a frame of its own; whether it becomes a tab of the existing window is up to the native window tabs of macOS, not to this plugin.
- **Updates.** The IDE ignores `updatePluginsUrl`. It matches an installed plugin by id against the repositories listed in *Manage Plugin Repositories* and stores the source in `options/pluginUpdateSources.xml`; until a repository lists the plugin it shows "Unable to identify where … was installed from".
- **Icon.** The Plugins list caches the icon per row: a freshly installed plugin shows its icon after the page is reopened.

## Verifying

Against the running IDE, with a project that has a GitLab remote and a merge request — take the project path and the merge request number from the user:

```sh
curl "http://localhost:63342/api/glmr/ping"
curl "http://localhost:63342/api/glmr/mr?project=<abs path>&iid=<n>"                    # 200, the merge request opens
curl "http://localhost:63342/api/glmr/mr?project=<closed project>&iid=<n>"              # 200 {"opening":true}, the IDE opens the project, then the merge request
curl "http://localhost:63342/api/glmr/mr?project=<abs path>&iid=<n>&checkout=branch"    # the IDE checks the branch out
curl "http://localhost:63342/api/glmr/mr?project=<abs path>&iid=<n>&checkout=worktree"  # the IDE opens a worktree
```

- The trust dialog is checked with a directory the IDE has never seen (a fresh clone without `.idea`): ask the user to answer "Don't Open" once — nothing opens, a "GLMR Bridge" balloon appears — and "Trust Project" the second time.

- Install a new build with `Settings | Plugins | ⚙ | Install Plugin from Disk…`. Do not restart the IDE: an agent session may be running inside it, and the plugin does not need it.
- The IDE log has `glmr bridge: …` lines and the load and unload events of the plugin (`DynamicPlugins`). On macOS it is `~/Library/Logs/JetBrains/<IDE><version>/idea.log`.
- UI effects cannot be seen from the shell: ask the user what the IDE shows.
- `checkout=branch` and `checkout=worktree` change the working tree of a real project. Run them only when the user asks, and agree on how to restore the project afterwards.
- Before a reflective call is shipped, check the target methods against the real jars: load them with a plain JVM (`<IDE>/Contents/jbr/Contents/Home/bin/java`) and list the methods by name.

What was verified in GoLand 2026.3.2: with 0.1.6 — `ping`; bad parameters → `400`; unknown endpoint → `404`; a merge request opens in 4 ms; `checkout=branch` switches the project in 5 s and is a no-op when the branch is current; `checkout=worktree` creates the worktree and opens the project in 4 s; install and upgrade without restart; the IDE comes to the front in 0.5 s. With 0.1.8 — an unknown directory → `404`; a closed project is opened by the IDE as a tab and the merge request opens in it; the trust dialog: "Don't Open" gives the balloon without any error, "Trust Project" creates the project and the merge request opens in it.

Not verified: the bridge called right after an IDE start; IDE versions older than 2026.3.

## Known behaviour

- An unknown iid answers `200` and leaves an error tab in the tool window: the iid always comes from the merge request list, so this is accepted.
- When a project with an opened merge request diff is reopened, the IDE logs `EditorsSplitters: No file exists: gitlabmr://…` for the stale tab. It is the IDE restoring editor state before the GitLab plugin is ready; harmless.
- An IDE that answers `/api/about` but not `/api/glmr/ping` does not have the plugin.

## Rejected alternatives

No need to re-evaluate them:

- **MCP `run_ide_script`** of the bundled MCP server: it needs Brave Mode in the MCP Server settings, the registry key `mcp.ide.script.toolset.enabled` and a Kotlin script engine (GoLand bundles none), and it shows a confirmation dialog per script.
- **Raw git from outside**: it loses the IDE's handling of forks, uncommitted changes, review mode and worktrees, and the IDE only notices the new branch through its file watchers.
- **The IDE's own REST and protocol commands** (`/api/file`, `navigate/reference`, install plugin, project set): none of them selects a merge request.

## Relation to GLMR

[GLMR](https://github.com/vlanse/glmr) calls this endpoint and embeds the zip as a plugin repository; the integration settings live there. A change of the contract goes together with a change in GLMR: update `README.md` here and `AGENTS.md` there.

## Roadmap

- Open questions: the cold start of the IDE; which older IDE versions still have every reflective target (the lookup of the project-opening method tries three shapes and answers `422` when there is none).
- The bridge only opens projects. Starting an IDE that is not running, and everything about settings, stays with GLMR.
