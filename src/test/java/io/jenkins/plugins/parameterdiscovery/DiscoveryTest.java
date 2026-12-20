package io.jenkins.plugins.parameterdiscovery;

import static org.junit.jupiter.api.Assertions.*;

import hudson.model.ParametersDefinitionProperty;
import hudson.model.Result;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import jenkins.branch.BranchProperty;
import jenkins.branch.BranchSource;
import jenkins.branch.DefaultBranchPropertyStrategy;
import jenkins.branch.NoTriggerBranchProperty;
import jenkins.plugins.git.GitSCMSource;
import jenkins.plugins.git.traits.BranchDiscoveryTrait;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class DiscoveryTest {
    private boolean previousLocalCheckout;

    @org.junit.jupiter.api.BeforeEach
    void allowTestRepo() {
        previousLocalCheckout = hudson.plugins.git.GitSCM.ALLOW_LOCAL_CHECKOUT;
        hudson.plugins.git.GitSCM.ALLOW_LOCAL_CHECKOUT = true;
    }

    @org.junit.jupiter.api.AfterEach
    void restoreCheckout() {
        hudson.plugins.git.GitSCM.ALLOW_LOCAL_CHECKOUT = previousLocalCheckout;
    }

    @TempDir
    Path repo;

    WorkflowMultiBranchProject parent;
    static final String FORM = """
        pipeline {
            agent none
            parameters {
                string(name:'TARGET', defaultValue:'staging', trim:true, description:'Destination')
                booleanParam(name:'VERIFY', defaultValue:true)
                choice(name:'COLOR', choices:['blue','red'])
                text(name:'NOTES',defaultValue:'Ready')
            }
            stages { stage('Inspect') { steps { echo "Submitted ${params.TARGET} ${params.VERIFY} ${params.COLOR} ${params.NOTES}" } } }
        }
        """;

    private void git(String... args) throws Exception {
        var command = new java.util.ArrayList<>(List.of(
                "git",
                "-c",
                "user.name=Test",
                "-c",
                "user.email=test@example.invalid",
                "-c",
                "commit.gpgSign=false",
                "-c",
                "core.autocrlf=false"));
        command.addAll(List.of(args));
        Process p = new ProcessBuilder(command)
                .directory(repo.toFile())
                .redirectErrorStream(true)
                .start();
        String log = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), log);
    }

    private void commit(String contents) throws Exception {
        Files.writeString(repo.resolve("Jenkinsfile"), contents);
        git("add", "Jenkinsfile");
        git("commit", "-qm", "Update form");
    }

    private WorkflowJob index() throws Exception {
        parent.scheduleBuild2(0).getFuture().get();
        try (var log = parent.getComputation().getLogInputStream()) {
            assertEquals(
                    Result.SUCCESS,
                    parent.getComputation().getResult(),
                    new String(log.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        }
        return assertNotNullJob(parent.getItem("main"));
    }

    private WorkflowJob assertNotNullJob(WorkflowJob job) throws Exception {
        assertNotNull(job, parent.getComputation().getLogText().toString());
        return job;
    }

    private WorkflowJob setup(JenkinsRule j) throws Exception {
        return setup(j, true);
    }

    private WorkflowJob setup(JenkinsRule j, boolean manual) throws Exception {
        git("init", "-q", "-b", "main");
        commit(FORM);
        parent = j.jenkins.createProject(WorkflowMultiBranchProject.class, "demo");
        parent.setProjectFactory(new DiscoveryFactory());
        GitSCMSource scm = new GitSCMSource(repo.toUri().toString());
        scm.setTraits(List.of(new BranchDiscoveryTrait()));
        BranchSource source = new BranchSource(scm);
        if (manual)
            source.setStrategy(new DefaultBranchPropertyStrategy(new BranchProperty[] {new NoTriggerBranchProperty()}));
        parent.getSourcesList().add(source);
        return index();
    }

    @Test
    void discoversBeforeFirstRun(JenkinsRule j) throws Exception {
        WorkflowJob job = setup(j);
        j.waitUntilNoActivity();
        assertNull(job.getLastBuild());
        var parameters = job.getProperty(ParametersDefinitionProperty.class);
        assertNotNull(parameters);
        assertEquals(List.of("TARGET", "VERIFY", "COLOR", "NOTES"), parameters.getParameterDefinitionNames());
        assertEquals(
                "staging",
                parameters
                        .getParameterDefinition("TARGET")
                        .getDefaultParameterValue()
                        .getValue());
    }

    @Test
    void nativeFormSubmitsFirstBuildAndRejectsAnOldRevision(JenkinsRule j) throws Exception {
        WorkflowJob job = setup(j);
        try (var wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false)) {
            var page = wc.goTo(job.getUrl() + "build");
            var form = page.getFormByName("parameters");
            assertTrue(page.asNormalizedText().contains("Destination"));
            assertTrue(page.asNormalizedText().contains("Jenkinsfile"));
            commit(FORM.replace("staging", "testing"));
            var rejected = j.submit(form);
            assertEquals(409, rejected.getWebResponse().getStatusCode());
            assertNull(job.getLastBuild());
            index();
            page = wc.goTo(job.getUrl() + "build");
            form = page.getFormByName("parameters");
            org.htmlunit.html.HtmlInput target = form.getFirstByXPath(".//input[@value='testing']");
            assertNotNull(target);
            target.setValue("  qa  ");
            j.submit(form);
            j.waitUntilNoActivity();
            var run = job.getLastBuild();
            assertNotNull(run);
            j.assertBuildStatusSuccess(run);
            j.assertLogContains("Submitted qa true blue Ready", run);
            assertNotNull(job.getProperty(DiscoveredParameters.class), "Declarative lost the form after the first run");
        }
    }

    @Test
    void runtimeJobPropertyReplacementWinsOnNextScan(JenkinsRule j) throws Exception {
        var job = setup(j);
        commit(FORM.replace(
                "steps { echo",
                "steps { script { properties([parameters([string(name: 'RUNTIME', defaultValue: 'owned')])]) }; echo"));
        index();
        var generatedId = job.getProperty(DiscoveredParameters.class).getFormId();
        j.buildAndAssertSuccess(job);
        assertNull(job.getProperty(DiscoveredParameters.class));
        assertFalse(job.getConfigFile().asString().contains(generatedId));
        assertEquals(
                List.of("RUNTIME"),
                job.getProperty(ParametersDefinitionProperty.class).getParameterDefinitionNames());
        commit(FORM.replace("TARGET", "REGION"));
        index();
        assertNull(job.getProperty(DiscoveredParameters.class));
        assertEquals(
                List.of("RUNTIME"),
                job.getProperty(ParametersDefinitionProperty.class).getParameterDefinitionNames());
    }

    @Test
    void decorationChangesMemoryOnlyAndIndexingPersistsTheForm(JenkinsRule j) throws Exception {
        var job = setup(j);
        var config = job.getConfigFile();
        String before = config.asString();
        commit(FORM.replace("TARGET", "REGION"));
        parent.getProjectFactory().decorate(job);
        var updated = job.getProperty(DiscoveredParameters.class);
        assertNotNull(updated.getParameterDefinition("REGION"));
        assertTrue(before.equals(config.asString()), "Branch API owns the save after decoration");
        index();
        assertTrue(config.asString().contains(updated.getFormId()));
        assertNull(job.getLastBuild());
    }

    @Test
    void declarativeTracksRenamedAndRemovedFieldsAcrossBuilds(JenkinsRule j) throws Exception {
        var job = setup(j);
        j.assertLogContains("Submitted staging true blue Ready", j.buildAndAssertSuccess(job));
        commit(FORM.replace("TARGET", "REGION").replace("staging", "east"));
        index();
        j.assertLogContains("Submitted east true blue Ready", j.buildAndAssertSuccess(job));
        assertEquals(
                List.of("REGION", "VERIFY", "COLOR", "NOTES"),
                job.getProperty(DiscoveredParameters.class).getParameterDefinitionNames());
        commit("pipeline { agent none; stages { stage('Check') { steps { echo 'done' } } } }");
        index();
        assertNull(job.getProperty(ParametersDefinitionProperty.class));
        j.buildAndAssertSuccess(job);
        assertNull(job.getProperty(ParametersDefinitionProperty.class));
    }

    @Test
    void rescansCacheByRevisionAndRetireOnlyOwnedDefinitions(JenkinsRule j) throws Exception {
        WorkflowJob job = setup(j);
        var initial = job.getProperty(DiscoveredParameters.class);
        assertNotNull(initial);
        index();
        assertEquals(
                initial.getFormId(), job.getProperty(DiscoveredParameters.class).getFormId());
        commit(FORM.replace("staging", "production"));
        index();
        var next = job.getProperty(DiscoveredParameters.class);
        assertNotEquals(initial.getFormId(), next.getFormId());
        assertEquals(
                "production",
                next.getParameterDefinition("TARGET").getDefaultParameterValue().getValue());
        commit(FORM.replace("'staging'", "env.BRANCH_NAME"));
        index();
        assertNull(job.getProperty(ParametersDefinitionProperty.class));
        job.addProperty(new ParametersDefinitionProperty(new hudson.model.StringParameterDefinition("MANUAL")));
        commit(FORM);
        index();
        assertEquals(
                List.of("MANUAL"),
                job.getProperty(ParametersDefinitionProperty.class).getParameterDefinitionNames());
        assertNull(job.getLastBuild());
    }

    @Test
    void adminCanPreviewThenRefreshButReadOnlyUsersCannot(JenkinsRule j) throws Exception {
        WorkflowJob job = setup(j);
        commit(FORM.replace("TARGET", "REGION"));
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new org.jvnet.hudson.test.MockAuthorizationStrategy()
                .grant(jenkins.model.Jenkins.READ, hudson.model.Item.READ)
                .everywhere()
                .to("viewer")
                .grant(jenkins.model.Jenkins.ADMINISTER)
                .everywhere()
                .to("admin"));
        String path = job.getUrl() + "parameter-discovery/";
        try (var user =
                j.createWebClient().withThrowExceptionOnFailingStatusCode(false).login("viewer")) {
            for (String endpoint : List.of("refresh", "preview", "submit")) {
                var request = new org.htmlunit.WebRequest(
                        new java.net.URL(j.getURL(), path + endpoint), org.htmlunit.HttpMethod.POST);
                assertEquals(403, user.loadWebResponse(user.addCrumb(request)).getStatusCode(), endpoint);
            }
        }
        try (var admin =
                j.createWebClient().withThrowExceptionOnFailingStatusCode(false).login("admin")) {
            admin.assertFails(path + "refresh", 405);
            var view = admin.goTo(path);
            var preview = j.submit(view.getFormByName("preview"));
            assertTrue(preview.asNormalizedText().contains("REGION"));
            assertNotNull(job.getProperty(ParametersDefinitionProperty.class).getParameterDefinition("TARGET"));
            commit(FORM.replace("TARGET", "REGION").replace("staging", "latest"));
            var stale = j.submit(preview.getFormByName("refresh"));
            assertEquals(409, stale.getWebResponse().getStatusCode());
            assertNotNull(job.getProperty(ParametersDefinitionProperty.class).getParameterDefinition("TARGET"));
            preview = j.submit(admin.goTo(path).getFormByName("preview"));
            assertTrue(preview.asNormalizedText().contains("latest"));
            j.submit(preview.getFormByName("refresh"));
            assertNotNull(job.getProperty(ParametersDefinitionProperty.class).getParameterDefinition("REGION"));
            assertTrue(job.getConfigFile()
                    .asString()
                    .contains(job.getProperty(DiscoveredParameters.class).getFormId()));
            assertNull(job.getLastBuild());
        }
    }

    @Test
    void ignoredBranchCannotInjectParametersAndOrdinaryFactoryStaysOff(JenkinsRule j) throws Exception {
        WorkflowJob job = setup(j);
        git("checkout", "-qb", "unreviewed");
        commit(FORM.replace("TARGET", "UNTRUSTED"));
        git("checkout", "-q", "main");
        index();
        WorkflowJob ignored = parent.getItem("unreviewed");
        assertNotNull(ignored);
        assertNull(ignored.getProperty(ParametersDefinitionProperty.class));
        assertNotNull(job.getProperty(DiscoveredParameters.class));
        assertNull(ignored.getLastBuild());
        parent.setProjectFactory(new org.jenkinsci.plugins.workflow.multibranch.WorkflowBranchProjectFactory());
        parent.save();
        index();
        assertNull(ignored.getProperty(ParametersDefinitionProperty.class));
        assertNull(job.getProperty(DiscoveredParameters.class));
    }

    @Test
    void formAndFactoryPersistAcrossConfigurationAndRestart(JenkinsRule j) throws Throwable {
        var original = setup(j);
        var factory = (DiscoveryFactory) parent.getProjectFactory();
        factory.setTrustedBranches("main, release/*");
        parent.save();
        j.configRoundtrip(parent);
        j.waitUntilNoActivity();
        assertInstanceOf(DiscoveryFactory.class, parent.getProjectFactory());
        assertEquals("main, release/*", ((DiscoveryFactory) parent.getProjectFactory()).getTrustedBranches());
        String id = original.getProperty(DiscoveredParameters.class).getFormId();
        j.restart();
        parent = j.jenkins.getItemByFullName("demo", WorkflowMultiBranchProject.class);
        assertNotNull(parent);
        var restored = parent.getItem("main");
        assertNotNull(restored);
        var prop = restored.getProperty(DiscoveredParameters.class);
        assertNotNull(prop);
        assertEquals(id, prop.getFormId());
        assertEquals(
                "staging",
                prop.getParameterDefinition("TARGET").getDefaultParameterValue().getValue());
        assertNull(restored.getLastBuild());
    }

    @Test
    void apiChecksRevisionAndPassesValuesBeforeScheduling(JenkinsRule j) throws Exception {
        WorkflowJob job = setup(j);
        try (var wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false)) {
            String url = job.getUrl() + "buildWithParameters?TARGET=api&VERIFY=false&COLOR=red&NOTES=accepted";
            commit(FORM.replace("staging", "changed"));
            var oldRequest =
                    new org.htmlunit.WebRequest(new java.net.URL(j.getURL(), url), org.htmlunit.HttpMethod.POST);
            assertEquals(409, wc.loadWebResponse(wc.addCrumb(oldRequest)).getStatusCode());
            assertNull(job.getLastBuild());
            index();
            var newRequest =
                    new org.htmlunit.WebRequest(new java.net.URL(j.getURL(), url), org.htmlunit.HttpMethod.POST);
            assertEquals(201, wc.loadWebResponse(wc.addCrumb(newRequest)).getStatusCode());
            j.waitUntilNoActivity();
            var run = job.getLastBuild();
            assertNotNull(run);
            j.assertBuildStatusSuccess(run);
            j.assertLogContains("Submitted api false red accepted", run);
        }
    }

    @Test
    void honorsCustomPathAndNestedTrustedBranches(JenkinsRule j) throws Exception {
        setup(j);
        git("checkout", "-qb", "release/linux");
        Files.createDirectories(repo.resolve("ci"));
        Files.writeString(repo.resolve("ci/build.groovy"), FORM.replace("TARGET", "CHANNEL"));
        git("add", "ci/build.groovy");
        git("commit", "-qm", "CI entry point");
        git("checkout", "-q", "main");
        var discovery = (DiscoveryFactory) parent.getProjectFactory();
        discovery.setTrustedBranches("release/*");
        discovery.setScriptPath("ci/build.groovy");
        parent.scheduleBuild2(0).getFuture().get();
        var job = parent.getItem("release%2Flinux");
        assertNotNull(job);
        assertEquals(
                "ci/build.groovy", job.getProperty(DiscoveredParameters.class).getPath());
        assertNotNull(job.getProperty(DiscoveredParameters.class).getParameterDefinition("CHANNEL"));
        assertNull(job.getLastBuild());
    }

    @Test
    void automaticIndexBuildUsesDeclaredDefaults(JenkinsRule j) throws Exception {
        var job = setup(j, false);
        j.waitUntilNoActivity();
        var first = job.getLastBuild();
        assertNotNull(first);
        assertEquals(1, first.getNumber());
        j.assertBuildStatusSuccess(first);
        j.assertLogContains("Submitted staging true blue Ready", first);
        assertEquals(
                "blue",
                first.getAction(hudson.model.ParametersAction.class)
                        .getParameter("COLOR")
                        .getValue());
    }

    @Test
    void invalidUtf8RetiresOldDefaultsInsteadOfLeavingThemForAutomaticBuilds(JenkinsRule j) throws Exception {
        WorkflowJob job = setup(j);
        assertNotNull(job.getProperty(DiscoveredParameters.class));
        Files.write(repo.resolve("Jenkinsfile"), new byte[] {(byte) 0xc3, 0x28});
        git("commit", "-qam", "Malformed input");
        index();
        assertNull(job.getProperty(ParametersDefinitionProperty.class));
        assertNull(job.getLastBuild());
    }

    @Test
    void outageIsRetryableAndDoesNotQueueOrInvalidateTheForm(JenkinsRule j) throws Exception {
        var job = setup(j);
        try (var wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false)) {
            var form = wc.goTo(job.getUrl() + "build").getFormByName("parameters");
            var api = new org.htmlunit.WebRequest(
                    new java.net.URL(j.getURL(), job.getUrl() + "buildWithParameters?TARGET=safe"),
                    org.htmlunit.HttpMethod.POST);
            Files.move(repo.resolve(".git"), repo.resolve("offline"));
            try {
                var failure = j.submit(form);
                assertEquals(503, failure.getWebResponse().getStatusCode());
                assertTrue(failure.asNormalizedText().contains("Back to job"));
                assertFalse(failure.asNormalizedText().contains(repo.toString()));
                assertEquals(503, wc.loadWebResponse(wc.addCrumb(api)).getStatusCode());
                assertNull(job.getLastBuild());
                assertFalse(job.isInQueue());
            } finally {
                Files.move(repo.resolve("offline"), repo.resolve(".git"));
            }
            assertTrue(wc.goTo(job.getUrl() + "build").asNormalizedText().contains("Destination"));
            assertNull(job.getLastBuild());
        }
    }

    @Test
    void previewExplainsOptionChangesAndNamesRemovedFields(JenkinsRule j) throws Exception {
        var job = setup(j);
        commit(FORM.replace("'blue','red'", "'blue','violet'")
                .replace("Ready", "First\\nSecond")
                .replace("TARGET", "REGION")
                .replace("Destination", "Store <b>value</b>"));
        try (var wc = j.createWebClient()) {
            var page = wc.goTo(job.getUrl() + "parameter-discovery/");
            var preview = j.submit(page.getFormByName("preview"));
            var text = preview.asNormalizedText();
            assertTrue(text.contains("violet"), text);
            assertEquals(
                    List.of("blue", "violet"),
                    preview.querySelectorAll("table.jenkins-table ol li").stream()
                            .map(org.htmlunit.html.DomNode::getTextContent)
                            .toList());
            assertTrue(preview.querySelectorAll("table.jenkins-table pre").stream()
                    .anyMatch(node -> node.getTextContent().equals("First\nSecond")));
            assertTrue(text.contains("Store <b>value</b>"), text);
            assertTrue(text.contains("Removed") && text.contains("TARGET"), text);
            assertTrue(text.contains("Added") && text.contains("REGION"), text);
            assertTrue(text.contains("Changed") && text.contains("COLOR"), text);
            assertNotNull(job.getProperty(ParametersDefinitionProperty.class).getParameterDefinition("TARGET"));
            assertNull(job.getLastBuild());
        }
    }

    private static org.htmlunit.WebRequest post(JenkinsRule j, String path) throws Exception {
        return new org.htmlunit.WebRequest(new java.net.URL(j.getURL(), path), org.htmlunit.HttpMethod.POST);
    }

    @Test
    void folderReviewAndBranchBuildAreIndependentPermissions(JenkinsRule j) throws Exception {
        var job = setup(j);
        var path = job.getUrl() + "parameter-discovery/";
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new org.jvnet.hudson.test.MockAuthorizationStrategy()
                .grant(jenkins.model.Jenkins.READ, hudson.model.Item.READ)
                .everywhere()
                .to("builder", "reviewer", "branchEditor")
                .grant(hudson.model.Item.CONFIGURE)
                .onItems(parent)
                .to("reviewer")
                .grant(hudson.model.Item.CONFIGURE)
                .onItems(job)
                .to("branchEditor")
                .grant(hudson.model.Item.BUILD)
                .onItems(job)
                .to("builder"));
        commit(FORM.replace("staging", "reviewed"));
        try (var anonymous = j.createWebClient().withThrowExceptionOnFailingStatusCode(false)) {
            anonymous.assertFails(path, 403);
        }
        for (String name : List.of("builder", "branchEditor")) {
            try (var user = j.createWebClient()
                    .withThrowExceptionOnFailingStatusCode(false)
                    .login(name)) {
                user.assertFails(path, 403);
                for (String action : List.of("preview", "refresh")) {
                    assertEquals(
                            403,
                            user.loadWebResponse(user.addCrumb(post(j, path + action)))
                                    .getStatusCode());
                }
                assertFalse(user.goTo(job.getUrl()).asNormalizedText().contains("Jenkinsfile parameters"));
            }
        }
        try (var user =
                j.createWebClient().withThrowExceptionOnFailingStatusCode(false).login("reviewer")) {
            user.assertFails(path + "preview", 405);
            assertEquals(403, user.loadWebResponse(post(j, path + "refresh")).getStatusCode());
            var preview = j.submit(user.goTo(path).getFormByName("preview"));
            assertTrue(preview.asNormalizedText().contains("reviewed"));
            j.submit(preview.getFormByName("refresh"));
            assertEquals(
                    "reviewed",
                    job.getProperty(DiscoveredParameters.class)
                            .getParameterDefinition("TARGET")
                            .getDefaultParameterValue()
                            .getValue());
            for (String url : List.of(path + "submit", job.getUrl() + "buildWithParameters")) {
                assertEquals(
                        403, user.loadWebResponse(user.addCrumb(post(j, url))).getStatusCode());
            }
            assertNull(job.getLastBuild());
            assertFalse(job.isInQueue());
        }
        // Jenkins renders the form with a 405 on GET because scheduling requires POST.
        try (var user =
                j.createWebClient().withThrowExceptionOnFailingStatusCode(false).login("builder")) {
            j.submit(user.goTo(job.getUrl() + "build").getFormByName("parameters"));
            j.waitUntilNoActivity();
            var run = job.getLastBuild();
            assertNotNull(run);
            assertEquals(1, run.getNumber());
            j.assertBuildStatusSuccess(run);
            j.assertLogContains("Submitted reviewed true blue Ready", run);
        }
    }
}
