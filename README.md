# glmr-jb-integration

JetBrains IDE plugin that lets [GLMR](https://github.com/vlanse/glmr) open GitLab merge requests in the IDE.
No UI: adds a loopback-only endpoint to the IDE built-in server that hands a merge request over to the bundled GitLab plugin.

## HTTP API

Base URL: `http://localhost:<port>/api/glmr`, where `<port>` is the IDE built-in server port: `63342` unless it is taken, then the IDE picks the next free one.

| Endpoint | Result |
|---|---|
| `GET /ping` | `200 {"version":"…"}` |
| `GET /mr?project=<abs path>&iid=<n>` | `200 {"status":"ok"}`: the Merge Requests tool window opens with the merge request and its diff, and the IDE comes to the front |

Errors: `400` bad parameters, `409 {"error":"project is not open"}`, `422 {"error":…}` GitLab plugin missing or unsupported, `500 {"error":…}` unexpected.
A `404` on `/api/glmr/*` means the plugin is not installed in this IDE.

The project must already be open in the IDE and connected to GitLab (`Settings | Version Control | GitLab`); the plugin never opens projects.

## Build

    JAVA_HOME=/path/to/jbr ./gradlew buildPlugin

Needs a JDK (the JBR of any installed JetBrains IDE works) and a locally installed IDE; its path is set in `build.gradle.kts`.
The result is `build/distributions/glmr-jb-integration-<version>.zip`.

## Install

`Settings | Plugins | ⚙ | Install Plugin from Disk…` and pick the zip. The plugin is dynamic: no restart needed.

## Compatibility

Works in any IDE that bundles the GitLab plugin. The GitLab plugin is called through reflection by method name, so the plugin is not tied to an IDE version; if that internal API changes, the endpoint answers `422` with the reason instead of failing.
