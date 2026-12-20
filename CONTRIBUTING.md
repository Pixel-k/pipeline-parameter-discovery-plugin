# Build and test

Use JDK 21, Maven 3.9.16 and Git. From the source root run

    mvn -s settings.xml -B -ntp clean verify

The settings file adds the public Jenkins Maven repository. Substitute an approved mirror if needed. Tests use temporary local Git repositories and ephemeral Jenkins controllers. The Git test fixture enables local checkout inside the test JVM and restores its previous setting. Never enable it on the production controller to run these tests.

The output is `target/pipeline-parameter-discovery.hpi`. For a separate installation check on a trusted, isolated development host, set JAVA_HOME and use Python 3 with the path to the Jenkins 2.580.3 WAR

    python smoke_hpi.py /path/to/jenkins-war-2.580.3.war

This uses the packaged HPI plus the test dependency set, a temporary home and a loopback-only ephemeral port. It checks plugin activation, factory registration and bundled resources, then terminates that test process. Never point a production controller at the test home.

## CI and security

GitHub Actions runs Maven verification on Linux with Java 25 and Windows with Java 21. The Jenkins Security Scan runs separately. Check the code scanning results for the commit even when the security workflow succeeds. A completed analysis may still report findings. Keep the Jenkinsfile for the Jenkins project CI build after hosting.

## Regression testing

Run the standard suite before submitting changes. The default build uses the development version from the POM. To reproduce the local candidate version, add `-Dchangelist=0.4.1`. No release credentials are needed. Use a trusted development host with Git on PATH.

The default suite exercises a small folder using SCM API test fixtures. Scale it up with

    mvn -s settings.xml -B -ntp -Dscale=1000 -Dtest=FolderTest test

This uses real Jenkins branch jobs and an in-memory SCM with distinct file contents. The test verifies every default and every form ID. It checks 1,000, zero and one content reads on initial, unchanged and single-change scans respectively. It also covers a mismatched branch and a slow interruptible provider.

## Optional live tests

These tests load additional branch source plugins only in the test controller. Run them separately from offline CI. The public GitHub test reads the master branch of jenkinsci/pipeline-examples and suppresses automatic builds. It explicitly sets the test controller's GitHub rate limit strategy to ThrottleOnOver. It uses anonymous access and can fail on quota exhaustion or if the upstream fixture changes.

    mvn -s settings.xml -B -ntp -Pproviders -Dtest=ProviderTest#github test

To run the local Gitea test, obtain a verified Gitea binary with SQLite support. In one terminal run

    python tools/gitea_fixture.py /path/to/gitea 120

Wait for the Ready message. In another terminal at the same source root run

    mvn -s settings.xml -B -ntp -Pproviders -Dbranches=120 -Dtest=ProviderTest#gitea test

The branch count must match in both commands. Use 500 for the longer exercise. The server uses a temporary home, a loopback port and a disposable account. The test creates one branch change over Git and verifies every branch after both scans. No Pipeline runs are allowed. Remove the marker `target/fixture-url` when finished to stop the server and discard the home. Start a new fixture for each test run. Do not run a clean build while it is serving. This test needs a host where local users are trusted.

### Private repository and fork checks

On a trusted development machine, use a verified Gitea executable with SQLite, Git, Python 3 and Maven on PATH. Run the private test separately from the branch-count fixture. This command starts the server and launches Maven for you.

    python tools/gitea_fixture.py /path/to/gitea private

Tested with Gitea 28.5.0. The script creates two disposable users, verifies anonymous denial, grants the contributor read access, forks a private repository and opens a real pull request with a distinct Jenkinsfile. It creates a read-scoped token for this server only. The child Maven process receives the token through its environment and registers it in the test folder's credential store. Use a trusted checkout, avoid debug logging or environment dumps and never supply personal credentials. The fixture stops the server and discards its temporary data when the process exits normally.

The Jenkins test checks the main branch and both pull request checkout strategies under two provider trust policies. No builds are permitted. It checks the indexing log for the test token and fork-only field. The standard suite separately tests anonymous access, read-only users, builders, folder reviewers, branch editors, administrators, CSRF and configuration changes while a read is in progress.

The Jenkinsfile at the repository root targets ci.jenkins.io. It uses the Jenkins shared library. The example in examples/ is the pipeline that demonstrates a discoverable form.
