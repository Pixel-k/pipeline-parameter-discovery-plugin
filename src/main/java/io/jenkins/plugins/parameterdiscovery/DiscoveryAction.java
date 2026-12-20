package io.jenkins.plugins.parameterdiscovery;

import hudson.Extension;
import hudson.model.Action;
import hudson.model.ChoiceParameterDefinition;
import hudson.model.Item;
import hudson.model.ParameterDefinition;
import hudson.model.StringParameterDefinition;
import hudson.security.ACL;
import hudson.security.AccessControlled;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import jenkins.model.TransientActionFactory;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.StaplerResponse2;
import org.kohsuke.stapler.interceptor.RequirePOST;

public final class DiscoveryAction implements Action, AccessControlled {
    private final WorkflowJob job;

    DiscoveryAction(WorkflowJob job) {
        this.job = job;
    }

    @Override
    public String getUrlName() {
        return "parameter-discovery";
    }

    @Override
    public String getDisplayName() {
        return "Jenkinsfile parameters";
    }

    @Override
    public String getIconFileName() {
        return hasPermission(Item.CONFIGURE) ? "symbol-parameters" : null;
    }

    private WorkflowMultiBranchProject folder() {
        return (WorkflowMultiBranchProject) job.getParent();
    }

    public WorkflowJob getJob() {
        return job;
    }

    /** The review page is authorized against the multibranch folder, not the individual branch. */
    @Override
    public ACL getACL() {
        return folder().getACL();
    }

    @RequirePOST
    public void doPreview(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, ServletException {
        checkPermission(Item.CONFIGURE);
        Discovery.Plan plan = inspect(req, rsp);
        if (plan == null) return;
        req.setAttribute("reviewMessage", plan.message());
        req.setAttribute("reviewRows", rows(plan));
        req.setAttribute("removeForm", plan.definitions().isEmpty());
        req.setAttribute(
                "reviewRevision",
                plan.snapshot() == null ? "" : plan.snapshot().revision().toString());
        if (plan.changed()) req.setAttribute("reviewToken", reviewToken(plan));
        req.getView(this, "index.jelly").forward(req, rsp);
    }

    public record ReviewRow(String change, ParameterDefinition field) {
        public List<String> choices() {
            return field instanceof ChoiceParameterDefinition choice ? choice.getChoices() : List.of();
        }

        public boolean trimmed() {
            return field instanceof StringParameterDefinition text && text.isTrim();
        }
    }

    private static List<ReviewRow> rows(Discovery.Plan plan) {
        var current = new LinkedHashMap<String, ParameterDefinition>();
        if (plan.previous() != null)
            for (var p : plan.previous().getParameterDefinitions()) current.put(p.getName(), p);
        var rows = new ArrayList<ReviewRow>();
        for (var field : plan.definitions()) {
            var prior = current.remove(field.getName());
            String change = prior == null ? "Added" : prior.equals(field) ? "Unchanged" : "Changed";
            rows.add(new ReviewRow(change, field));
        }
        for (var removed : current.values()) rows.add(new ReviewRow("Removed", removed));
        return rows;
    }

    private static String reviewToken(Discovery.Plan plan) {
        String previous = plan.previous() == null ? "new" : plan.previous().getFormId();
        var snapshot = plan.snapshot();
        return snapshot == null
                ? previous
                : previous + "|" + snapshot.source().getId() + "|" + snapshot.path() + "|" + snapshot.revision();
    }

    void problem(StaplerRequest2 req, StaplerResponse2 rsp, int status, String message)
            throws IOException, ServletException {
        rsp.setStatus(status);
        req.setAttribute("problemMessage", message);
        req.getView(this, "problem.jelly").forward(req, rsp);
    }

    private Discovery.Plan inspect(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, ServletException {
        Discovery.Plan plan;
        try {
            plan = Discovery.inspect(job);
        } catch (InterruptedException | IOException | RuntimeException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            // SCM exceptions may include repository URLs and credentials.
            problem(req, rsp, 503, "Unable to read a trusted Jenkinsfile. Check SCM and rescan.");
            return null;
        }
        checkPermission(Item.CONFIGURE);
        if (plan == null) {
            problem(req, rsp, 409, "Another configuration owns this job's parameters.");
        } else if (plan.snapshot() != null && !plan.snapshot().current(job)) {
            problem(req, rsp, 409, "The branch configuration changed. Review the parameters again.");
        } else {
            return plan;
        }
        return null;
    }

    @RequirePOST
    public void doRefresh(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, ServletException {
        checkPermission(Item.CONFIGURE);
        Discovery.Plan plan = inspect(req, rsp);
        if (plan == null) return;
        if (!plan.changed()
                || !reviewToken(plan).equals(req.getParameter("reviewToken"))
                || !plan.apply(job, Discovery.Save.IMMEDIATE)) {
            problem(req, rsp, 409, "The preview changed. Review the parameters again.");
            return;
        }
        rsp.sendRedirect(req.getContextPath() + "/" + job.getUrl());
    }

    @RequirePOST
    public void doSubmit(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, ServletException {
        job.checkPermission(Item.BUILD);
        var property = job.getProperty(DiscoveredParameters.class);
        if (property == null || !job.isBuildable()) {
            problem(req, rsp, 409, "This form is no longer available.");
            return;
        }
        property._doBuild(req, rsp, null);
    }

    @Extension
    public static final class Factory extends TransientActionFactory<WorkflowJob> {
        @Override
        public Class<WorkflowJob> type() {
            return WorkflowJob.class;
        }

        @Override
        public Collection<? extends Action> createFor(WorkflowJob job) {
            return job.getParent() instanceof WorkflowMultiBranchProject folder
                            && folder.getProjectFactory() instanceof DiscoveryFactory
                    ? List.of(new DiscoveryAction(job))
                    : List.of();
        }
    }
}
