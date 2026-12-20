package io.jenkins.plugins.parameterdiscovery;

import hudson.model.BooleanParameterDefinition;
import hudson.model.ChoiceParameterDefinition;
import hudson.model.ParameterDefinition;
import hudson.model.StringParameterDefinition;
import hudson.model.TaskListener;
import hudson.model.TextParameterDefinition;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import jenkins.branch.Branch;
import jenkins.scm.api.SCMFileSystem;
import jenkins.scm.api.SCMHead;
import jenkins.scm.api.SCMRevision;
import jenkins.scm.api.SCMSource;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.multibranch.BranchJobProperty;
import org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject;
import org.jenkinsci.plugins.workflow.support.concurrent.Timeout;

final class Discovery {
    private Discovery() {}

    static void decorate(WorkflowJob job) {
        try {
            var plan = inspect(job);
            if (plan != null) plan.apply(job, Save.BY_BRANCH_API);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            java.util.logging.Logger.getLogger(Discovery.class.getName())
                    .log(
                            java.util.logging.Level.WARNING,
                            "Discovery skipped for {0} ({1}). Check SCM access and API quota, then rescan.",
                            new Object[] {job.getFullName(), e.getClass().getSimpleName()});
        }
    }

    @FunctionalInterface
    private interface Lookup<T> {
        T run() throws IOException, InterruptedException;
    }

    // Keep SCM calls on the indexing thread. Providers may already hold reentrant locks there.
    private static <T> T timed(Lookup<T> lookup) throws IOException, InterruptedException {
        int seconds = Math.max(1, Integer.getInteger("io.jenkins.plugins.parameterdiscovery.scmTimeoutSeconds", 30));
        long start = System.nanoTime();
        long budget = TimeUnit.SECONDS.toNanos(seconds);
        try (var ignored = Timeout.limit(seconds, TimeUnit.SECONDS)) {
            T result = lookup.run();
            if (System.nanoTime() - start < budget) return result;
        } catch (InterruptedException interrupted) {
            if (System.nanoTime() - start < budget) throw interrupted;
        }
        throw new java.net.SocketTimeoutException("SCM discovery timed out");
    }

    static Plan inspect(WorkflowJob job) throws IOException, InterruptedException {
        return timed(() -> plan(job));
    }

    private static Plan plan(WorkflowJob job) throws IOException, InterruptedException {
        var old = job.getProperty(hudson.model.ParametersDefinitionProperty.class);
        if (old != null && !(old instanceof DiscoveredParameters)) return null;
        var previous = (DiscoveredParameters) old;
        Snapshot snapshot = resolveTip(job);
        if (snapshot == null)
            return new Plan(
                    previous, null, List.of(), "Discovery is disabled for this branch or its revision is untrusted.");
        if (previous != null && previous.matches(snapshot)) {
            return new Plan(previous, snapshot, previous.getParameterDefinitions(), "The form is up to date.");
        }
        try {
            var definitions = snapshot.read();
            return new Plan(
                    previous,
                    snapshot,
                    definitions,
                    definitions.isEmpty() ? "No parameters are declared." : "Review the proposed form.");
        } catch (IllegalArgumentException | java.nio.charset.CharacterCodingException unsupported) {
            return new Plan(
                    previous,
                    snapshot,
                    List.of(),
                    "Unsupported or invalid Jenkinsfile. Discovery will leave parameter handling to Jenkins.");
        }
    }

    enum Save {
        BY_BRANCH_API,
        IMMEDIATE
    }

    record Plan(
            DiscoveredParameters previous, Snapshot snapshot, List<ParameterDefinition> definitions, String message) {
        boolean changed() {
            return previous == null ? !definitions.isEmpty() : !previous.matches(snapshot);
        }

        boolean apply(WorkflowJob job, Save save) throws IOException {
            if (!changed()) return true;
            synchronized (job) {
                if (previous != job.getProperty(hudson.model.ParametersDefinitionProperty.class)) return false;
                if (snapshot != null && !snapshot.current(job)) return false;
                try (var change = new hudson.BulkChange(job)) {
                    if (previous != null) job.removeProperty(previous);
                    if (!definitions.isEmpty()) job.addProperty(new DiscoveredParameters(snapshot, definitions));
                    // BranchProjectFactory.decorate must only update memory. Branch API saves the job.
                    if (save == Save.IMMEDIATE) change.commit();
                }
            }
            return true;
        }
    }

    record Snapshot(SCMSource source, SCMRevision revision, String path) {
        // Recheck local policy after slow provider calls without a second network request.
        boolean current(WorkflowJob job) {
            var target = targetFor(job);
            return target != null
                    && target.source() == source
                    && target.head().equals(revision.getHead())
                    && target.path().equals(path);
        }

        List<ParameterDefinition> read() throws IOException, InterruptedException {
            try (var files = SCMFileSystem.of(source, revision.getHead(), revision)) {
                if (files == null || !sameRevision(revision, files.getRevision()))
                    throw new IOException("No pinned file system");
                var file = files.child(path);
                if (!file.isFile()) throw new IOException("Script is not a regular file");
                byte[] bytes;
                try (var stream = file.content()) {
                    bytes = stream.readNBytes(ParameterReader.MAX_BYTES + 1);
                }
                if (bytes.length > ParameterReader.MAX_BYTES) throw new IllegalArgumentException("Script too large");
                String text = StandardCharsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(bytes))
                        .toString();
                return ParameterReader.read(text).stream()
                        .map(Discovery::definition)
                        .toList();
            }
        }
    }

    static Snapshot resolve(WorkflowJob job) throws IOException, InterruptedException {
        return timed(() -> resolveTip(job));
    }

    private record Target(SCMSource source, SCMHead head, String path) {}

    private static Target targetFor(WorkflowJob job) {
        var property = job.getProperty(BranchJobProperty.class);
        if (!(job.getParent() instanceof WorkflowMultiBranchProject parent)
                || !(parent.getProjectFactory() instanceof DiscoveryFactory factory)
                || property == null
                || property.getBranch() instanceof Branch.Dead) return null;
        Branch branch = property.getBranch();
        var head = branch.getHead();
        if (!factory.allows(head)) return null;
        SCMSource source = parent.getSCMSource(branch.getSourceId());
        return source == null ? null : new Target(source, head, factory.getScriptPath());
    }

    private static Snapshot resolveTip(WorkflowJob job) throws IOException, InterruptedException {
        var target = targetFor(job);
        if (target == null) return null;
        var source = target.source();
        var head = target.head();
        SCMRevision tip = source.fetch(head, TaskListener.NULL);
        if (tip == null
                || !tip.isDeterministic()
                || !head.equals(tip.getHead())
                || !sameRevision(tip, source.getTrustedRevision(tip, TaskListener.NULL))) return null;
        var snapshot = new Snapshot(source, tip, target.path());
        return snapshot.current(job) ? snapshot : null;
    }

    // SCMRevision.equals can compare only the commit hash, even across different heads.
    static boolean sameRevision(SCMRevision expected, SCMRevision actual) {
        return actual != null
                && actual.isDeterministic()
                && expected.getHead().equals(actual.getHead())
                && expected.equals(actual);
    }

    private static ParameterDefinition definition(ParameterReader.Spec spec) {
        return switch (spec.type()) {
            case "booleanParam" ->
                new BooleanParameterDefinition(spec.name(), Boolean.parseBoolean(spec.value()), spec.description());
            case "choice" ->
                new ChoiceParameterDefinition(spec.name(), spec.choices().toArray(String[]::new), spec.description());
            case "text" -> {
                var text = new TextParameterDefinition(spec.name(), spec.value(), spec.description());
                text.setTrim(spec.trim());
                yield text;
            }
            case "string" -> new StringParameterDefinition(spec.name(), spec.value(), spec.description(), spec.trim());
            default -> throw new IllegalArgumentException("Unknown parameter");
        };
    }
}
