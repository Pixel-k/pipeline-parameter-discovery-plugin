package io.jenkins.plugins.parameterdiscovery;

import hudson.Extension;
import hudson.XmlFile;
import hudson.model.Saveable;
import hudson.model.listeners.SaveableListener;
import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.scm.api.SCMHead;
import jenkins.scm.api.SCMHeadOrigin;
import jenkins.scm.api.mixin.ChangeRequestSCMHead;
import jenkins.scm.api.mixin.TagSCMHead;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.multibranch.WorkflowBranchProjectFactory;
import org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** Opt-in build configuration. Jenkins still owns branch creation, trigger policy and Pipeline execution. */
public final class DiscoveryFactory extends WorkflowBranchProjectFactory {
    private volatile String trustedBranches = "main, master";

    @DataBoundConstructor
    public DiscoveryFactory() {}

    public String getTrustedBranches() {
        return trustedBranches;
    }

    @DataBoundSetter
    public void setTrustedBranches(String value) {
        trustedBranches = value == null ? "" : value;
    }

    boolean allows(SCMHead head) {
        if (head instanceof ChangeRequestSCMHead
                || head instanceof TagSCMHead
                || !SCMHeadOrigin.DEFAULT.equals(head.getOrigin())) return false;
        String name = head.getName();
        String rules = trustedBranches;
        if (rules == null) return false;
        for (String part : rules.split("[,\\r\\n]")) {
            String rule = part.strip();
            if (rule.equals(name)
                    || (rule.length() > 2
                            && rule.endsWith("/*")
                            && name.startsWith(rule.substring(0, rule.length() - 1)))) return true;
        }
        return false;
    }

    @Override
    public WorkflowJob decorate(WorkflowJob job) {
        super.decorate(job);
        Discovery.decorate(job);
        return job;
    }

    @Extension
    public static final class DescriptorImpl extends AbstractWorkflowBranchProjectFactoryDescriptor {
        @Override
        public String getDisplayName() {
            return Messages.DiscoveryFactory_DisplayName();
        }
    }

    /** Yield to another factory or an explicitly installed runtime form on the same save. */
    @Extension
    public static final class Cleanup extends SaveableListener {
        @Override
        public void onChange(Saveable object, XmlFile file) {
            if (object instanceof WorkflowJob job
                    && job.getProperty(DiscoveredParameters.class) != null
                    && job.getParent() instanceof WorkflowMultiBranchProject folder
                    && (!(folder.getProjectFactory() instanceof DiscoveryFactory)
                            || DiscoveredParameters.hasExternalForm(job))) {
                try {
                    job.removeProperty(DiscoveredParameters.class);
                } catch (IOException e) {
                    Logger.getLogger(DiscoveryFactory.class.getName())
                            .log(Level.WARNING, "Could not retire discovered parameters on {0}", job.getFullName());
                }
            }
        }
    }
}
