package io.jenkins.plugins.parameterdiscovery;

import static org.junit.jupiter.api.Assertions.*;

import hudson.model.ParametersDefinitionProperty;
import hudson.model.Result;
import hudson.scm.SCM;
import hudson.scm.SCMDescriptor;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import jenkins.branch.BranchProperty;
import jenkins.branch.BranchSource;
import jenkins.branch.DefaultBranchPropertyStrategy;
import jenkins.branch.NoTriggerBranchProperty;
import jenkins.scm.api.*;
import jenkins.scm.impl.mock.*;
import org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
public class FolderTest {
    @TestExtension
    public static class Files extends SCMFileSystem.Builder {
        final Map<String, byte[]> contents = new java.util.concurrent.ConcurrentHashMap<>();
        boolean wrongHead;
        volatile long delay;
        volatile Runnable onRead = () -> {};
        int reads;

        @Override
        public boolean supports(SCMSource source) {
            return source instanceof MockSCMSource;
        }

        @Override
        public boolean supports(SCM scm) {
            return false;
        }

        @Override
        protected boolean supportsDescriptor(SCMDescriptor descriptor) {
            return false;
        }

        @Override
        protected boolean supportsDescriptor(SCMSourceDescriptor descriptor) {
            return descriptor.clazz == MockSCMSource.class;
        }

        @Override
        public SCMFileSystem build(SCMSource source, SCMHead head, SCMRevision rev) {
            var revision = (MockSCMRevision) rev;
            var opened = wrongHead ? new MockSCMRevision(new MockSCMHead("different"), revision.getHash()) : rev;
            return new MockSCMFileSystem(opened) {
                @Override
                public SCMFile getRoot() {
                    return new MockSCMFile() {
                        @Override
                        public SCMFile newChild(String name, boolean directory) {
                            return new MockSCMFile() {
                                @Override
                                public Type type() {
                                    return "Jenkinsfile".equals(name) ? Type.REGULAR_FILE : Type.NONEXISTENT;
                                }

                                @Override
                                public InputStream content() throws InterruptedException {
                                    if (delay > 0) Thread.sleep(delay);
                                    reads++;
                                    onRead.run();
                                    return new ByteArrayInputStream(contents.get(revision.getHash()));
                                }
                            };
                        }
                    };
                }
            };
        }
    }

    private Files files;
    private WorkflowMultiBranchProject folder;

    private void setup(JenkinsRule j, MockSCMController repo) throws Exception {
        files = j.jenkins.getExtensionList(Files.class).get(0);
        repo.createRepository("demo");
        folder = j.jenkins.createProject(WorkflowMultiBranchProject.class, "demo");
        var factory = new DiscoveryFactory();
        factory.setTrustedBranches("master, team/*");
        folder.setProjectFactory(factory);
        var source = new BranchSource(new MockSCMSource(repo, "demo", new MockSCMDiscoverBranches()));
        source.setStrategy(new DefaultBranchPropertyStrategy(new BranchProperty[] {new NoTriggerBranchProperty()}));
        folder.getSourcesList().add(source);
    }

    private void put(MockSCMController repo, String branch, String value) throws Exception {
        var bytes = DiscoveryTest.FORM.replace("staging", value).getBytes(StandardCharsets.UTF_8);
        repo.addFile("demo", branch, "Defaults " + value, "Jenkinsfile", bytes);
        files.contents.put(repo.getRevision("demo", branch), bytes);
    }

    private void scan(int expected) throws Exception {
        int reads = files.reads;
        long start = System.nanoTime();
        folder.scheduleBuild2(0).getFuture().get(5, TimeUnit.MINUTES);
        System.out.printf(
                "SCAN jobs=%d elapsedMs=%d contentReads=%d%n",
                folder.getItems().size(), (System.nanoTime() - start) / 1000000, files.reads - reads);
        try (var log = folder.getComputation().getLogInputStream()) {
            assertEquals(
                    Result.SUCCESS,
                    folder.getComputation().getResult(),
                    new String(log.readNBytes(1500), StandardCharsets.UTF_8));
        }
        assertEquals(expected, folder.getItems().size());
        for (var job : folder.getItems()) {
            assertNull(job.getLastBuild());
            assertFalse(job.isInQueue());
        }
    }

    @Test
    void discoveryYieldsWhenAnotherWriterChangesTheFormDuringARead(JenkinsRule j) throws Exception {
        try (var repo = MockSCMController.create()) {
            setup(j, repo);
            put(repo, "master", "before");
            scan(1);
            var job = folder.getItem("master");
            var external = new ParametersDefinitionProperty(new hudson.model.StringParameterDefinition("EXTERNAL"));
            files.onRead = () -> {
                try {
                    job.removeProperty(ParametersDefinitionProperty.class);
                    job.addProperty(external);
                } catch (java.io.IOException ex) {
                    throw new AssertionError(ex);
                }
            };
            put(repo, "master", "after");
            scan(1);
            assertSame(external, job.getProperty(ParametersDefinitionProperty.class));
            assertNull(job.getProperty(DiscoveredParameters.class));
            scan(1);
            assertEquals(2, files.reads);
            assertSame(external, job.getProperty(ParametersDefinitionProperty.class));
            assertTrue(job.getConfigFile().asString().contains("EXTERNAL"));
        }
    }

    @Test
    void retainedOrphanLosesTheFormOnDiskAndRecoversWhenReopened(JenkinsRule j) throws Exception {
        try (var repo = MockSCMController.create()) {
            setup(j, repo);
            folder.setOrphanedItemStrategy(
                    new com.cloudbees.hudson.plugins.folder.computed.DefaultOrphanedItemStrategy(false, "", ""));
            repo.createBranch("demo", "team/release");
            put(repo, "team/release", "first");
            scan(1);
            var job = folder.getItem("team%2Frelease");
            var id = job.getProperty(DiscoveredParameters.class).getFormId();
            assertTrue(job.getConfigFile().asString().contains(id));
            repo.deleteBranch("demo", "team/release");
            scan(1);
            assertFalse(job.isBuildable());
            assertNull(job.getProperty(ParametersDefinitionProperty.class));
            assertFalse(job.getConfigFile().asString().contains(id));
            repo.createBranch("demo", "team/release");
            put(repo, "team/release", "reopened");
            scan(1);
            assertTrue(job.isBuildable());
            assertEquals(
                    "reopened",
                    job.getProperty(DiscoveredParameters.class)
                            .getParameterDefinition("TARGET")
                            .getDefaultParameterValue()
                            .getValue());
        }
    }

    @Test
    void aTrustChangeDuringTheReadPreventsPublishingTheForm(JenkinsRule j) throws Exception {
        try (var repo = MockSCMController.create()) {
            setup(j, repo);
            put(repo, "master", "must-not-appear");
            var factory = (DiscoveryFactory) folder.getProjectFactory();
            files.onRead = () -> factory.setTrustedBranches("");
            scan(1);
            assertEquals(1, files.reads);
            assertNull(folder.getItem("master").getProperty(ParametersDefinitionProperty.class));
        }
    }

    @Test
    void reviewPermissionMustStillHoldWhenTheReadCompletes(JenkinsRule j) throws Exception {
        try (var repo = MockSCMController.create()) {
            setup(j, repo);
            put(repo, "master", "first");
            scan(1);
            var job = folder.getItem("master");
            var before = job.getProperty(DiscoveredParameters.class).getFormId();
            j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
            j.jenkins.setAuthorizationStrategy(new org.jvnet.hudson.test.MockAuthorizationStrategy()
                    .grant(jenkins.model.Jenkins.READ, hudson.model.Item.READ, hudson.model.Item.CONFIGURE)
                    .everywhere()
                    .to("reviewer"));
            put(repo, "master", "pending-default");
            try (var user = j.createWebClient()
                    .withThrowExceptionOnFailingStatusCode(false)
                    .login("reviewer")) {
                var page = user.goTo(job.getUrl() + "parameter-discovery/");
                assertEquals(200, page.getWebResponse().getStatusCode());
                assertEquals(1, files.reads, "Opening the review page must not read the Jenkinsfile");
                assertFalse(page.asNormalizedText().contains("pending-default"));
                var preview = j.submit(page.getFormByName("preview"));
                assertEquals(2, files.reads);
                assertTrue(preview.asNormalizedText().contains("pending-default"));
                files.onRead =
                        () -> j.jenkins.setAuthorizationStrategy(new org.jvnet.hudson.test.MockAuthorizationStrategy()
                                .grant(jenkins.model.Jenkins.READ, hudson.model.Item.READ)
                                .everywhere()
                                .to("reviewer"));
                var result = j.submit(preview.getFormByName("refresh"));
                assertEquals(403, result.getWebResponse().getStatusCode());
                assertEquals(before, job.getProperty(DiscoveredParameters.class).getFormId());
                assertNull(job.getLastBuild());
            }
        }
    }

    @Test
    void refusesPinnedFileSystemForAnotherHeadWithEqualRevision(JenkinsRule j) throws Exception {
        try (var repo = MockSCMController.create()) {
            setup(j, repo);
            put(repo, "master", "allowed");
            scan(1);
            assertNotNull(folder.getItem("master").getProperty(ParametersDefinitionProperty.class));
            files.wrongHead = true;
            put(repo, "master", "different");
            scan(1);
            var form = folder.getItem("master").getProperty(ParametersDefinitionProperty.class);
            assertEquals(1, files.reads);
            assertNotNull(form);
            assertEquals(
                    "allowed",
                    form.getParameterDefinition("TARGET")
                            .getDefaultParameterValue()
                            .getValue());
        }
    }

    @Test
    void rescansScaleWithChangedFilesAndNeverMixBranchDefaults(JenkinsRule j) throws Exception {
        int size = Integer.getInteger("scale", 20);
        assertTrue(size >= 2);
        try (var repo = MockSCMController.create()) {
            setup(j, repo);
            put(repo, "master", "primary");
            for (int i = 1; i < size; i++) {
                var branch = "team/b" + i;
                repo.createBranch("demo", branch);
                put(repo, branch, "v" + i);
            }
            scan(size);
            assertEquals(size, files.reads);
            var ids = new HashMap<String, String>();
            for (var job : folder.getItems()) {
                var form = job.getProperty(DiscoveredParameters.class);
                assertNotNull(form, job.getName());
                ids.put(job.getName(), form.getFormId());
            }
            scan(size);
            assertEquals(size, files.reads);
            put(repo, "team/b1", "changed");
            scan(size);
            assertEquals(size + 1, files.reads);
            for (var job : folder.getItems()) {
                var form = job.getProperty(DiscoveredParameters.class);
                String name = job.getName();
                String expected = switch (name) {
                    case "master" -> "primary";
                    case "team%2Fb1" -> "changed";
                    default -> "v" + name.substring("team%2Fb".length());
                };
                assertEquals(
                        expected,
                        form.getParameterDefinition("TARGET")
                                .getDefaultParameterValue()
                                .getValue(),
                        name);
                assertEquals(!expected.equals("changed"), ids.get(name).equals(form.getFormId()));
            }
        }
    }

    @Test
    void firstScanTimeoutLeavesNoPartialFormAndRecoversWithoutANewCommit(JenkinsRule j) throws Exception {
        String key = "io.jenkins.plugins.parameterdiscovery.scmTimeoutSeconds";
        String before = System.getProperty(key);
        try (var repo = MockSCMController.create()) {
            setup(j, repo);
            put(repo, "master", "recover");
            files.delay = 4500;
            System.setProperty(key, "1");
            scan(1);
            var job = folder.getItem("master");
            assertNull(job.getProperty(ParametersDefinitionProperty.class));
            assertEquals(0, files.reads);
            files.delay = 0;
            scan(1);
            assertEquals(
                    "recover",
                    job.getProperty(DiscoveredParameters.class)
                            .getParameterDefinition("TARGET")
                            .getDefaultParameterValue()
                            .getValue());
            assertEquals(1, files.reads);
        } finally {
            if (before == null) System.clearProperty(key);
            else System.setProperty(key, before);
        }
    }

    @Test
    void providerDelayDoesNotReplaceDefaultsAndRecoveryWorks(JenkinsRule j) throws Exception {
        String key = "io.jenkins.plugins.parameterdiscovery.scmTimeoutSeconds";
        String before = System.getProperty(key);
        try (var repo = MockSCMController.create()) {
            setup(j, repo);
            put(repo, "master", "first");
            scan(1);
            files.delay = 4500;
            put(repo, "master", "after");
            System.setProperty(key, "1");
            scan(1);
            var job = folder.getItem("master");
            assertEquals(
                    "first",
                    job.getProperty(ParametersDefinitionProperty.class)
                            .getParameterDefinition("TARGET")
                            .getDefaultParameterValue()
                            .getValue());
            files.delay = 0;
            scan(1);
            assertEquals(
                    "after",
                    job.getProperty(ParametersDefinitionProperty.class)
                            .getParameterDefinition("TARGET")
                            .getDefaultParameterValue()
                            .getValue());
        } finally {
            if (before == null) System.clearProperty(key);
            else System.setProperty(key, before);
        }
    }
}
