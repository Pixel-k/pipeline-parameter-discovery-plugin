# Staging a local build

This candidate uses plugin ID `pipeline-parameter-discovery`. The GitHub and SCM coordinates in the POM are the intended Jenkins hosting location. They do not establish that the plugin has been accepted or published.

## Migrating from the 0.1.0 prototype

The old plugin ID was `jenkinsfile-parameter-discovery`. Jenkins treats the two IDs as separate plugins. **Never install them together.** They define classes with the same names. Rehearse the change against a restorable copy of the controller.

1. Record the script path, branch allowlist, build strategy and current forms for each project. Back up the Jenkins home and installed plugins. Pause automatic builds.
2. While the old plugin is loaded, empty the trusted branch list and rescan. Return each folder to the standard Jenkinsfile mode, verify the script path and rescan. Check disabled and orphaned items too. Confirm no job or folder configuration still references `io.jenkins.plugins.parameterdiscovery`.
3. Uninstall the prototype and restart before installing the new ID. If references remain, restore the backup and investigate those jobs before continuing.
4. Install the new candidate and reconfigure each project individually. The process is manual. Test it on staging before changing a live controller.

## Fresh staging installation

Use a disposable Jenkins 2.580.3 controller and its supported runtime with Pipeline, Declarative, Multibranch and an SCM provider. Verify the supplied digest and review the plugin manifest for the minimum dependency versions. Back up the controller and plugins. Upload the HPI from Manage Jenkins → Plugins → Advanced settings and restart. Confirm activation. Follow the first-run instructions in the README.

## Acceptance checks

- Start with a protected branch and automatic SCM triggering suppressed. A scan must show Build with Parameters before any run. Verify all four types and change one default in Git.
- Submit an old form and check HTTP 409. Preview the change with a folder configurator, apply it, and launch build 1 with a distinctive value. Check the log and the next scan.
- Test with the actual repository credentials, provider trust strategy and permission matrix. Include a genuine fork pull request. A viewer must be unable to refresh or build.
- Record scan time and API quota before expanding the trusted list. The controller system property `io.jenkins.plugins.parameterdiscovery.scmTimeoutSeconds` defaults to 30, with a minimum of 1. It bounds interruptible discovery work per lookup. Provider indexing outside discovery has its own deadlines. Set connection and read timeouts at the provider as well.
- Interrupt access, restore it, rescan and confirm recovery. Rehearse rollback as described in the README. Stop rollout on unexpected automatic builds, mismatched defaults, authentication failures or unacceptable quota consumption.

## Limits of the checks

A branch may advance after a submission. Scheduling via CLI, upstream jobs, events and other plugins bypasses HTTP freshness checks. Use a separate approval mechanism where a deployment must be tied to an immutable revision.
