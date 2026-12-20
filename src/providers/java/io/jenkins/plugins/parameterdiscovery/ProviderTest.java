package io.jenkins.plugins.parameterdiscovery;

import static org.junit.jupiter.api.Assertions.*;

import hudson.model.ParametersDefinitionProperty;
import hudson.model.Result;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import jenkins.branch.BranchProperty;
import jenkins.branch.BranchSource;
import jenkins.branch.DefaultBranchPropertyStrategy;
import jenkins.branch.NoTriggerBranchProperty;
import jenkins.scm.api.SCMSource;
import jenkins.scm.impl.trait.WildcardSCMHeadFilterTrait;
import org.jenkinsci.plugins.github_branch_source.GitHubSCMSource;
import org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class ProviderTest {
    static WorkflowMultiBranchProject folder(JenkinsRule j, SCMSource source, String path, String trusted)
            throws Exception {
        var project = j.jenkins.createProject(WorkflowMultiBranchProject.class, "provider");
        var factory = new DiscoveryFactory();
        factory.setScriptPath(path);
        factory.setTrustedBranches(trusted);
        project.setProjectFactory(factory);
        var branchSource = new BranchSource(source);
        branchSource.setStrategy(
                new DefaultBranchPropertyStrategy(new BranchProperty[] {new NoTriggerBranchProperty()}));
        project.getSourcesList().add(branchSource);
        return project;
    }

    static void scan(WorkflowMultiBranchProject project) throws Exception {
        long start = System.nanoTime();
        project.scheduleBuild2(0).getFuture().get(10, TimeUnit.MINUTES);
        try (var log = project.getComputation().getLogInputStream()) {
            String message = new String(log.readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(Result.SUCCESS, project.getComputation().getResult(), message);
            assertFalse(project.getItems().isEmpty(), message);
        }
        System.out.printf(
                "SCAN jobs=%d elapsedMs=%d%n", project.getItems().size(), (System.nanoTime() - start) / 1000000);
        for (var job : project.getItems()) {
            assertNull(job.getLastBuild());
            assertFalse(job.isInQueue());
        }
    }

    @Test
    void gitea(JenkinsRule j) throws Exception {
        var state = java.nio.file.Path.of(System.getProperty("fixtureDir", "target"));
        String url =
                java.nio.file.Files.readString(state.resolve("fixture-url")).strip();
        assertTrue(url.matches("http://127[.]0[.]0[.]1:[0-9]+"));
        int count = Integer.getInteger("branches", 500);
        var server = new org.jenkinsci.plugin.gitea.servers.GiteaServer("fixture", url, false, null, null);
        org.jenkinsci.plugin.gitea.servers.GiteaServers.get().addServer(server);
        var source = new org.jenkinsci.plugin.gitea.GiteaSCMSource(url, "fixture", "test-repo");
        source.setCredentialsId("anonymous");
        source.setTraits(List.of(new org.jenkinsci.plugin.gitea.BranchDiscoveryTrait(3)));
        var parent = folder(j, source, "Jenkinsfile", "main, release/*");
        scan(parent);
        assertEquals(count, parent.getItems().size());
        var keys = new java.util.HashMap<String, String>();
        for (var job : parent.getItems()) {
            var form = job.getProperty(DiscoveredParameters.class);
            assertNotNull(form, job.getName());
            keys.put(job.getName(), form.getFormId());
            assertEquals(
                    "staging",
                    form.getParameterDefinition("TARGET")
                            .getDefaultParameterValue()
                            .getValue());
        }
        var marker = state.resolve("change-branch");
        java.nio.file.Files.createFile(marker);
        for (int i = 0; i < 450 && java.nio.file.Files.exists(marker); i++) Thread.sleep(200);
        assertFalse(java.nio.file.Files.exists(marker));
        scan(parent);
        assertEquals(count, parent.getItems().size());
        for (var job : parent.getItems()) {
            var form = job.getProperty(DiscoveredParameters.class);
            boolean changed = job.getName().equals("main");
            assertEquals(changed, !keys.get(job.getName()).equals(form.getFormId()), job.getName());
            assertEquals(
                    changed ? "reviewed" : "staging",
                    form.getParameterDefinition("TARGET")
                            .getDefaultParameterValue()
                            .getValue());
        }
        System.out.println("GITEA verified " + count + " forms, one updated branch");
    }

    @Test
    void privateFork(JenkinsRule j) throws Exception {
        String url = System.getenv("DISCOVERY_TEST_URL");
        String token = System.getenv("DISCOVERY_TEST_TOKEN");
        assertNotNull(url, "Start this test using tools/gitea_fixture.py with private mode");
        assertTrue(url.matches("http://127[.]0[.]0[.]1:[0-9]+"));
        assertNotNull(token);
        var credential = new org.jenkinsci.plugin.gitea.credentials.PersonalAccessTokenImpl(
                com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL, "read-only", "Local private fixture", token);
        var server = new org.jenkinsci.plugin.gitea.servers.GiteaServer("private", url, false, null, null);
        org.jenkinsci.plugin.gitea.servers.GiteaServers.get().addServer(server);
        var source = new org.jenkinsci.plugin.gitea.GiteaSCMSource(url, "fixture", "test-repo");
        source.setCredentialsId(credential.getId());
        source.setTraits(List.of(
                new org.jenkinsci.plugin.gitea.BranchDiscoveryTrait(3),
                new org.jenkinsci.plugin.gitea.ForkPullRequestDiscoveryTrait(
                        3, new org.jenkinsci.plugin.gitea.ForkPullRequestDiscoveryTrait.TrustNobody())));
        var project = folder(j, source, "Jenkinsfile", "main, PR-1, PR-1-head, PR-1-merge");
        var store = java.util.stream.StreamSupport.stream(
                        com.cloudbees.plugins.credentials.CredentialsProvider.lookupStores(project)
                                .spliterator(),
                        false)
                .filter(candidate -> candidate.getContext() == project)
                .findFirst()
                .orElseThrow();
        assertTrue(store.addCredentials(com.cloudbees.plugins.credentials.domains.Domain.global(), credential));
        assertForkExcluded(project, token);
        // Even a provider configured to trust contributors cannot opt a PR into discovery.
        source.setTraits(List.of(
                new org.jenkinsci.plugin.gitea.BranchDiscoveryTrait(3),
                new org.jenkinsci.plugin.gitea.ForkPullRequestDiscoveryTrait(
                        3, new org.jenkinsci.plugin.gitea.ForkPullRequestDiscoveryTrait.TrustEveryone())));
        assertForkExcluded(project, token);
    }

    private static void assertForkExcluded(WorkflowMultiBranchProject project, String token) throws Exception {
        scan(project);
        assertEquals(3, project.getItems().size());
        var main = project.getItem("main");
        assertNotNull(main);
        var form = main.getProperty(DiscoveredParameters.class);
        assertNotNull(form);
        assertEquals(
                "staging",
                form.getParameterDefinition("TARGET").getDefaultParameterValue().getValue());
        assertNull(form.getParameterDefinition("FORK_ONLY"));
        var strategies = new java.util.HashSet<jenkins.scm.api.mixin.ChangeRequestCheckoutStrategy>();
        for (var job : project.getItems()) {
            if (job == main) continue;
            var head = job.getProperty(org.jenkinsci.plugins.workflow.multibranch.BranchJobProperty.class)
                    .getBranch()
                    .getHead();
            var request = assertInstanceOf(org.jenkinsci.plugin.gitea.PullRequestSCMHead.class, head);
            assertTrue(List.of("PR-1-head", "PR-1-merge", "PR-1").contains(head.getName()), head.getName());
            assertEquals("contributor", request.getOriginOwner());
            assertEquals("1", request.getId());
            assertInstanceOf(jenkins.scm.api.SCMHeadOrigin.Fork.class, head.getOrigin());
            assertNull(job.getProperty(ParametersDefinitionProperty.class));
            strategies.add(request.getCheckoutStrategy());
        }
        assertEquals(
                java.util.Set.of(
                        jenkins.scm.api.mixin.ChangeRequestCheckoutStrategy.HEAD,
                        jenkins.scm.api.mixin.ChangeRequestCheckoutStrategy.MERGE),
                strategies);
        try (var log = project.getComputation().getLogInputStream()) {
            String text = new String(log.readAllBytes(), StandardCharsets.UTF_8);
            assertFalse(text.contains(token));
            assertFalse(text.contains("FORK_ONLY"));
        }
        System.out.println("PRIVATE authenticated main and excluded fork HEAD + MERGE");
    }

    @Test
    void github(JenkinsRule j) throws Exception {
        org.jenkinsci.plugins.github_branch_source.GitHubConfiguration.get()
                .setApiRateLimitChecker(org.jenkinsci.plugins.github_branch_source.ApiRateLimitChecker.ThrottleOnOver);
        var source = new GitHubSCMSource("jenkinsci", "pipeline-examples");
        source.setTraits(List.of(
                new org.jenkinsci.plugins.github_branch_source.BranchDiscoveryTrait(3),
                new WildcardSCMHeadFilterTrait("master", "")));
        var parent =
                folder(j, source, "declarative-examples/simple-examples/propertiesOptionsandTriggers.groovy", "master");
        scan(parent);
        var job = parent.getItem("master");
        assertNotNull(job);
        var params = job.getProperty(ParametersDefinitionProperty.class);
        assertNotNull(
                params, "No form on master. Check controller logs for discovery timeouts and GitHub API throttling.");
        assertEquals(List.of("flag", "SOME_STRING"), params.getParameterDefinitionNames());
        assertEquals(
                true,
                params.getParameterDefinition("flag").getDefaultParameterValue().getValue());
        System.out.println(
                "GITHUB revision=" + job.getProperty(DiscoveredParameters.class).getRevisionLabel());
    }
}
