# Pipeline Parameter Discovery

An opt-in build configuration for **Multibranch Pipeline**. The first scan of an eligible branch creates the normal **Build with Parameters** form from its Declarative Jenkinsfile. A scan does not need a preliminary run to learn the parameters.

This plugin addresses [JENKINS-41929](https://github.com/jenkinsci/pipeline-model-definition-plugin/issues/978). It reads the configured Jenkinsfile from each eligible branch. If you want a shared form defined in the folder configuration, see [Multibranch Pipeline Parameterization](https://plugins.jenkins.io/multibranch-params/).

## First run

1. Install a compatible Pipeline suite including Declarative, Multibranch, Branch API, SCM API and your SCM provider. The HPI manifest lists exact minimums. Jenkins must be able to use a lightweight file system pinned to a deterministic revision.
2. Start with one disposable folder. For a local test build, see the [staging guide](docs/staging.md).
3. Configure a **Multibranch Pipeline**. Under **Build Configuration → Mode**, choose **by Jenkinsfile with parameter discovery**. This replaces the standard Jenkinsfile factory for this project only. Keep the correct **Script Path**, normally `Jenkinsfile`.
4. Under **Trusted branches**, specify exact names or prefixes, for example `main, release/*`. Defaults are `main, master`. A blank list disables discovery. Only allow branches whose writers you trust to set build parameters, including environment variable names. Keep branch protections in place. A prefix includes nested branches.
5. **For manual first builds**, configure the branch source's property strategy to **Suppress automatic SCM triggering** before the first scan. Otherwise Jenkins can schedule the first build with defaults immediately. Discovery does not change trigger policy.
6. Save and scan. Open the branch and choose **Build with Parameters**. Check the revision on the form. If the tip changed, rescan and reload the form. A folder configurator can also use **Jenkinsfile parameters → Preview parameters → Apply to job** to refresh just one branch without scheduling a build. The preview identifies added, changed, unchanged and removed fields. Review the choices, trim settings and descriptions before applying.

Use [the example Jenkinsfile](examples/Jenkinsfile) in a disposable repository. With automatic builds suppressed, verify there are no runs after the scan. Change the target default in Git and verify that the previous browser form is refused. Preview the new definition, apply it and launch one run with a non-default target.

## Supported contract

| Declaration | Accepted literal fields |
|---|---|
| `string`, `text` | name, optional defaultValue, description and boolean trim |
| `booleanParam` | name, optional boolean defaultValue and description |
| `choice` | name, nonempty list of string choices and optional description. The first choice is the default. |

Use one top-level Declarative pipeline with a stages section. Only a direct parameters block is read. Use simple names beginning with a letter or underscore followed by letters, digits, dots, underscores or hyphens. Names are limited to 128 ASCII characters and must be unique ignoring case. The reader limits UTF-8 input to 256 KiB, forms to 100 parameters, choices to 256 per list and individual strings to 8,192 UTF-16 units.

The reader builds a Groovy syntax tree without compiling or invoking the script. It checks a conservative subset of the form syntax. Jenkins still validates the full Pipeline when it executes. Comments and unrelated steps are ignored. Dynamic defaults, interpolation, password parameters, plugin-specific types, duplicate declarations and unsupported structures skip the entire discovered form. Do not put secrets in defaults or descriptions. Job readers may see them.

**Ownership.** Existing parameter properties maintained outside this plugin are left intact. This includes jobs already parameterized by a prior build. During adoption, prefer a fresh branch. A successful scan that sees no supported form retires only a previously discovered form. If a running Pipeline adds its own form with `properties()`, the plugin removes the generated form when Jenkins saves the job. Subsequent scans leave the runtime form in control. Avoid defining parameters in two places. Discovery does not merge definitions or restore them after a build.

**Trust and freshness.** Pull requests, tags, non-default origins and revisions whose SCM trust check returns a different revision are excluded. An unchanged managed revision skips reading and parsing the file again. A revision lookup still occurs. Network failures may leave the previous form visible. The managed browser and HTTP parameter endpoints recheck the current revision before accepting submissions. A changed form or revision returns HTTP 409. SCM lookup failures return HTTP 503. Neither response queues a build. Refresh after recovery. Use the normal POST `buildWithParameters` API with a caller holding Job/Build for automation. The UI form includes a per-form identifier and needs an up-to-date page. Jenkins crumb requirements apply.

**Limits.** The plugin does not freeze the repository between submission and execution. SCM events, CLI scheduling, upstream jobs and other code that schedules builds directly do not use the HTTP form checks. Use immutable artifacts and separate approval controls for deployments. Discovery performs synchronous SCM work during indexing and submission. Check provider timeouts and rate limits before enabling it on large folders. Heavyweight-only providers, scripted Pipelines and organization-folder-wide defaults are outside this release.

## Private repositories and permissions

Use a credential scoped to the multibranch folder and grant the provider the minimum read access needed to list branches, check trust and read files. Configure it in the branch source. Never embed it in a URL or a Jenkinsfile. Jenkins uses that credential for discovery even if the person viewing a job has no account on the Git host. Treat parameter names, descriptions, choices, defaults, revision labels and script paths as visible to job readers. Restrict Job/Read accordingly.

| Operation | Required access |
|---|---|
| Review or apply a refresh | Job/Read on the branch and Job/Configure on its multibranch folder |
| Submit a managed build | Job/Read and Job/Build on that branch |
| Change the trusted list or script path | Job/Configure on the folder |

These are separate checks. Branch configuration permission alone does not permit refresh. A reviewer still needs build permission to run a job. POST requests are subject to Jenkins CSRF protection. Use a Jenkins API token for automation and keep it separate from the SCM credential.

Discovery excludes fork and origin pull requests even if the provider trusts them. This controls the generated parameter form only. Use the provider's trust policy and Jenkins build strategies to control execution. For a pilot, suppress automatic triggering and use protected branches with restricted write access. A configuration change during a read can invalidate that result. Rescan after changing access.

## Scaling and failures

One eligible branch may require a separate tip lookup, trust check and lightweight file read. Discovery skips re-reading an unchanged managed form. Jobs without a managed form, including unsupported Jenkinsfiles, may be read again. Use narrow allowlists and monitor authenticated provider quotas. Folder scans can still be slow when content reads fall to zero.

A successful branch scan alone does not guarantee discovery succeeded. On a first-scan timeout the job may show **Build Now** with no form. Check the controller log for `Discovery skipped for` and the GitHub Branch Source logs for quota warnings. Verify SCM access and rescan after the provider recovers. No new commit is needed. Check the expected form before launching a manual build.

A discovery lookup has a cooperative 30-second deadline. On timeout Jenkins tries to interrupt that lookup. Provider calls that ignore interruption can still delay the scan. Existing managed defaults can remain visible during outages. A manual HTTP submission rechecks the revision. Automatic builds and direct scheduling can still use old defaults. For deployment jobs, suppress automatic triggering and validate the chosen artifact separately.

A malformed or unsupported form is retired on a successful read. An HTTP 409 calls for a fresh scan and a new form. An HTTP 503 from preview, refresh or submission indicates an SCM lookup failure. Restore access and retry. Verify provider file access and rate limits before raising the timeout.

## Rollback

Before removing the plugin, set the trusted branch list to blank and rescan all configured projects. Switch their mode back to the standard Jenkinsfile factory, retaining the script path. Confirm the generated forms are gone and the original trigger policy is appropriate. Make sure no disabled or orphaned jobs still depend on the plugin's persisted classes. Restore the tested backup if necessary. Only then uninstall and restart.


## Contributing

See [building and testing](CONTRIBUTING.md) for local, large-folder and provider tests. Security-sensitive findings belong in the [Jenkins security reporting process](https://www.jenkins.io/security/reporting/). The source is distributed under the [MIT license](LICENSE.md).
