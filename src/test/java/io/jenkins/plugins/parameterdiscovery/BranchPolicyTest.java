package io.jenkins.plugins.parameterdiscovery;

import static org.junit.jupiter.api.Assertions.*;

import jenkins.scm.api.SCMHead;
import jenkins.scm.api.SCMHeadOrigin;
import jenkins.scm.api.mixin.ChangeRequestSCMHead;
import jenkins.scm.api.mixin.TagSCMHead;
import org.junit.jupiter.api.Test;

class BranchPolicyTest {
    private final DiscoveryFactory factory = new DiscoveryFactory();

    @Test
    void sameNameDoesNotAuthorizeDifferentOriginsOrHeadTypes() {
        assertTrue(factory.allows(new SCMHead("main")));
        assertFalse(factory.allows(new SCMHead("main") {
            @Override
            public SCMHeadOrigin getOrigin() {
                return new SCMHeadOrigin.Fork("example");
            }
        }));
        assertFalse(factory.allows(new Tag()));
        assertFalse(factory.allows(new PullRequest()));
    }

    @Test
    void matchesWholeNamesAndExplicitPrefixesOnly() {
        factory.setTrustedBranches("main, release/*");
        assertFalse(factory.allows(new SCMHead("maintainer")));
        assertFalse(factory.allows(new SCMHead("release-candidate")));
        assertTrue(factory.allows(new SCMHead("release/team/linux")));
        factory.setTrustedBranches("  ");
        assertFalse(factory.allows(new SCMHead("main")));
    }

    private static final class Tag extends SCMHead implements TagSCMHead {
        Tag() {
            super("main");
        }

        @Override
        public long getTimestamp() {
            return 0;
        }
    }

    private static final class PullRequest extends SCMHead implements ChangeRequestSCMHead {
        PullRequest() {
            super("main");
        }

        @Override
        public String getId() {
            return "42";
        }

        @Override
        public SCMHead getTarget() {
            return new SCMHead("main");
        }
    }
}
