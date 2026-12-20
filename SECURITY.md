# Reporting a security issue

Follow the [Jenkins security reporting instructions](https://www.jenkins.io/security/reporting/). Report suspected vulnerabilities privately. Do not include tokens, repository credentials, production Jenkinsfiles or unredacted logs in public issues.

## Deployment checks

- Limit folder configuration and branch write access to trusted maintainers. Review the branch list and credential scope before saving.
- Treat discovered values as job metadata visible to Jenkins readers. Keep secrets out of names, descriptions, choices and defaults.
- Use protected branches, suppress automatic triggering during adoption and check the revision before the first build. The plugin does not control whether Jenkins executes pull requests.
- After a permission or repository change, rescan and verify the intended form. An outage can leave the prior form visible. A lookup cannot guarantee that a subsequent checkout will use the same revision.
- Use a separate approval and artifact verification process for deployment. CLI, upstream and event-triggered scheduling do not pass through the managed browser form.

See the [staging guide](docs/staging.md) for installation and rollback, and [testing instructions](CONTRIBUTING.md) for local permission and private fork exercises.
