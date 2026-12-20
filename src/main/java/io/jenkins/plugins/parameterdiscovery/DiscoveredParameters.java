package io.jenkins.plugins.parameterdiscovery;

import hudson.Extension;
import hudson.model.Item;
import hudson.model.Job;
import hudson.model.ParameterDefinition;
import hudson.model.ParametersDefinitionProperty;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import jenkins.model.OptionalJobProperty.OptionalJobPropertyDescriptor;
import jenkins.scm.api.SCMRevision;
import jenkins.util.TimeDuration;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.StaplerResponse2;

/** Distinct ownership so refresh never removes a form maintained by a different plugin. */
public final class DiscoveredParameters extends ParametersDefinitionProperty {
    private final String sourceId;
    private final String path;
    private final SCMRevision revision;
    private final String formId = UUID.randomUUID().toString();

    DiscoveredParameters(Discovery.Snapshot snapshot, List<ParameterDefinition> definitions) {
        super(new ArrayList<>(definitions));
        sourceId = snapshot.source().getId();
        path = snapshot.path();
        revision = snapshot.revision();
    }

    boolean matches(Discovery.Snapshot snapshot) {
        return snapshot != null
                && sourceId.equals(snapshot.source().getId())
                && path.equals(snapshot.path())
                && Discovery.sameRevision(revision, snapshot.revision());
    }

    public String getFormId() {
        return formId;
    }

    public String getRevisionLabel() {
        return revision.toString();
    }

    public String getPath() {
        return path;
    }

    // The Pipeline properties step can append a second property. A class lookup only returns the first.
    static boolean hasExternalForm(WorkflowJob job) {
        for (var property : job.getAllProperties()) {
            if (property instanceof ParametersDefinitionProperty && !(property instanceof DiscoveredParameters)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void _doBuild(StaplerRequest2 req, StaplerResponse2 rsp, TimeDuration delay)
            throws IOException, ServletException {
        owner.checkPermission(Item.BUILD);
        if (!validate(req, rsp, true)) return;
        owner.checkPermission(Item.BUILD);
        super._doBuild(req, rsp, delay);
    }

    @Override
    public void buildWithParameters(StaplerRequest2 req, StaplerResponse2 rsp, TimeDuration delay)
            throws IOException, ServletException {
        owner.checkPermission(Item.BUILD);
        if (!validate(req, rsp, false)) return;
        owner.checkPermission(Item.BUILD);
        super.buildWithParameters(req, rsp, delay);
    }

    private boolean validate(StaplerRequest2 req, StaplerResponse2 rsp, boolean browser)
            throws IOException, ServletException {
        if (!(owner instanceof WorkflowJob job)) {
            rsp.sendError(409, "This form is no longer available.");
            return false;
        }
        boolean matchingForm = !browser || formId.equals(req.getSubmittedForm().optString("discoveryForm"));
        int status = 409;
        try {
            if (matchingForm
                    && matches(Discovery.resolve(job))
                    && job.getProperty(DiscoveredParameters.class) == this
                    && !hasExternalForm(job)) return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            status = 503;
        } catch (IOException | RuntimeException unavailable) {
            status = 503;
        }
        String message = status == 503
                ? "Jenkins could not check the current revision. Retry when SCM is available."
                : "The branch or form changed. Rescan and review the current parameters.";
        if (browser) new DiscoveryAction(job).problem(req, rsp, status, message);
        else rsp.sendError(status, message);
        return false;
    }

    @Extension
    public static final class DescriptorImpl extends OptionalJobPropertyDescriptor {
        @Override
        public String getDisplayName() {
            return "Discovered Jenkinsfile parameters";
        }

        @Override
        @SuppressWarnings("rawtypes")
        public boolean isApplicable(Class<? extends Job> jobType) {
            return false;
        }
    }
}
