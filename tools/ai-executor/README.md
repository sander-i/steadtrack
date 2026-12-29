# SteadTrack AI Executor (REMOTE_AGENT)

External executor client for the SteadTrack AI task pool. Runs on any host with a local
Claude CLI and executes `CODING`, `TESTING`, `ACCEPTANCE` and `RELEASE` stages.

## Requirements

- Python 3.9+ (stdlib only)
- Git
- Claude Code CLI (`claude -p --output-format json`), authenticated for the node user
- Network access to SteadTrack (`STEADTRACK_BASE_URL`) and GitLab (`GITLAB_BASE_URL`)

## Install

Copy this `ai-executor` directory to the node, e.g. `~/.steadtrack/executor/app`:

```bash
python3 steadtrack_executor.py check-config --config ~/.steadtrack/executor/config.env
python3 steadtrack_executor.py heartbeat --config ~/.steadtrack/executor/config.env
python3 steadtrack_executor.py run --config ~/.steadtrack/executor/config.env
```

On Windows use `py -3 steadtrack_executor.py ...` or the full path to `python.exe`.

## Configuration (`config.env`, chmod 600)

See `config.env.example`. Key points:

- `STEADTRACK_EXECUTOR_NODE_NAME`: unique node name displayed in the Agent pool (e.g. `win-runner-01`, `worker-02`).
- `STEADTRACK_EXECUTOR_TOKEN`: per-node Service Token configured on the SteadTrack server via
  `STEADTRACK_AI_EXECUTOR_NODES` (or legacy `STEADTRACK_AI_EXECUTOR_TOKEN`).
- `GITLAB_DEV_TOKEN`: GitLab token used to create MRs, approve, query pipelines and push/fetch.
- `GITLAB_APPROVER_TOKEN`: optional approver token used for merge; falls back to dev token.
- Tokens are never written into git remotes or logs; git auth is passed per command through
  process-only config env and all log/error output is redacted.
- `CA_BUNDLE`: optional PEM bundle path for custom/internal CA roots (falls back to
  `SSL_CERT_FILE` or `GIT_SSL_CAINFO`). The executor validates the file exists at startup when
  configured. With `TLS_VERIFY=true`, SteadTrack/GitLab API and preview requests verify the chain
  using this bundle; with `GIT_SSL_VERIFY=true`, git fetch/push commands receive `GIT_SSL_CAINFO`
  plus process-only `http.sslCAInfo` and target-URL-scoped `http.<url>.sslCAInfo`, overriding a
  stale URL-scoped `sslCAInfo` in global `~/.gitconfig`. Set both verify flags to `false` only
  when TLS verification must be disabled.

## Project mapping (`projects.json`)

SteadTrack payload normally carries `repositoryUrl`, `gitlabProjectId` and `previewUrlTemplate`
from project config. The node can also override per project key:

```json
{
  "STEADTRACK": {
    "repositoryUrl": "https://gitlab.example.com/example-group/steadtrack.git",
    "gitlabProjectId": 6,
    "previewUrlTemplate": "https://preview.example.com",
    "localPath": "/optional/existing/clone"
  }
}
```

If `localPath` is omitted, the executor lazily creates a bare-working clone under
`STEADTRACK_EXECUTOR_WORK_ROOT/repos/<projectKey>` and fetches branches there. Jobs run in
detached `git worktree` checkouts under `STEADTRACK_EXECUTOR_WORK_ROOT/worktrees/` and are removed
after each job.

## Stage behavior

- `CODING`: runs Claude in the worktree; if files changed, commits and pushes `payload.branch`,
  waits for the branch pipeline and preview URL (when available), returns `commit`,
  `pipelineStatus`, `previewUrl`. No changes returns `noChanges=true`.
- `TESTING`: runs Claude read-only test verification on the branch worktree; returns
  `passed`, `passedCount`, `failedCount`, `skippedCount`, `commands`, `summary`.
- `ACCEPTANCE`: runs Claude read-only acceptance checks; returns `accepted`, `criteria`.
- `RELEASE`: creates/finds MR via GitLab API. If `releaseRequireApproval` is true and
  `mergeApproved` is false, returns `waitingApproval=true` without merging. Only after approval
  (or when approval is not required and `autoMerge=true`) does it approve and merge, then waits
  for the main pipeline.

## Heartbeats and cancellation

While idle the daemon sends heartbeats every `HEARTBEAT_INTERVAL_SECONDS`. During a job,
heartbeats and progress events continue while Claude/git/pipelines run; cancellation from the
server (`cancelJobIds` / `cancelRequested`) terminates the Claude process tree and fails the
job with `AI_CANCELLED`.

## Autostart

- Linux (systemd user or system unit): see `steadtrack-executor.service.example`.
- Windows: use Task Scheduler "At startup" or a service wrapper to run
  `python.exe steadtrack_executor.py run --config <path>`, working directory `ai-executor`.
  Keep the config file ACL restricted to the executor user.

## Tests

```bash
python3 -m unittest discover -s tests
```
