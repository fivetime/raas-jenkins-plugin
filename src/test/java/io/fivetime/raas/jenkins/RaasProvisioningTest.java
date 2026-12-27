package io.fivetime.raas.jenkins;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Label;
import hudson.model.Node;
import hudson.model.Result;
import hudson.model.queue.QueueTaskFuture;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.InboundAgentRule;
import org.jvnet.hudson.test.JenkinsRule;

/**
 * How many machines Jenkins asks for, with its real provisioner and a real WebSocket agent. Every machine asked
 * for is billed from the moment it connects, so one queued build has to cost exactly one.
 *
 * <p>Jenkins' own review timer is off here; {@link #review} runs a review when the test says so.
 */
public class RaasProvisioningTest {
    private static final String LABEL = "raas-ubuntu-24.04";
    private static int initialDelay;

    @Rule
    public JenkinsRule j = new JenkinsRule();

    @Rule
    public InboundAgentRule agents = new InboundAgentRule();

    private FakeRaas raas;
    private RaasCloud cloud;

    @BeforeClass
    public static void stopTheReviewTimer() {
        initialDelay = NodeProvisioner.NodeProvisionerInvoker.INITIALDELAY;
        NodeProvisioner.NodeProvisionerInvoker.INITIALDELAY = (int) TimeUnit.HOURS.toMillis(1);
    }

    @AfterClass
    public static void restoreTheReviewTimer() {
        NodeProvisioner.NodeProvisionerInvoker.INITIALDELAY = initialDelay;
    }

    @Before
    public void setUp() throws Exception {
        raas = new FakeRaas();
        SystemCredentialsProvider.getInstance().getCredentials().add(new UsernamePasswordCredentialsImpl(
                CredentialsScope.GLOBAL, "raas-cred", "RaaS application credential", "ac-1", "s3cret"));
        SystemCredentialsProvider.getInstance().save();
        cloud = new RaasCloud("raas", raas.url, "raas-cred");
        j.jenkins.clouds.add(cloud);
    }

    @After
    public void tearDown() {
        raas.close();
    }

    /** Jenkins keeps reviewing the queue while the machine boots; none of those reviews may ask for another. */
    @Test
    public void oneQueuedBuildAsksForOneMachine() throws Exception {
        QueueTaskFuture<FreeStyleBuild> build = queueBuild();
        reviewUntilRequested();
        for (int i = 0; i < 10; i++) {
            review();
        }
        assertEquals("machines requested while the first one was still booting", 1, requested());

        connect(theAgent());
        assertEquals(Result.SUCCESS, build.get(60, TimeUnit.SECONDS).getResult());
        for (int i = 0; i < 3; i++) {
            review();
        }
        assertEquals("machines requested for one build", 1, requested());
    }

    /**
     * A short build is over, and its node gone, before Jenkins next looks at what it asked for. Jenkins adds
     * whatever node the plan then hands it, so handing over the finished one would bring it back for good.
     */
    @Test
    public void aBuildFasterThanTheNextReviewLeavesNoNodeBehind() throws Exception {
        QueueTaskFuture<FreeStyleBuild> build = queueBuild();
        reviewUntilRequested();
        connect(theAgent());
        assertEquals(Result.SUCCESS, build.get(60, TimeUnit.SECONDS).getResult());
        for (int i = 0; i < 100 && !j.jenkins.getNodes().isEmpty(); i++) {
            Thread.sleep(100);
        }
        assertEquals("released after the build", List.of(), j.jenkins.getNodes());
        review();
        review();
        assertEquals("not brought back by the next review", List.of(), j.jenkins.getNodes());
    }

    /** A machine that will never connect must stop counting as on its way, or the build would wait forever. */
    @Test
    public void aNodeRemovedBeforeItConnectsEndsThePlan() throws Exception {
        NodeProvisioner.PlannedNode p =
                cloud.provision(new Cloud.CloudState(Label.get(LABEL), 0), 1).iterator().next();
        RaasAgent agent = theAgent();
        Thread.sleep(500);
        assertTrue("still on its way", !p.future.isDone());
        agent.terminate();
        ExecutionException e = assertThrows(ExecutionException.class, () -> p.future.get(10, TimeUnit.SECONDS));
        assertTrue("says why: " + e.getCause(), e.getCause().getMessage().contains("before it connected"));
    }

    private QueueTaskFuture<FreeStyleBuild> queueBuild() throws Exception {
        FreeStyleProject job = j.createFreeStyleProject();
        job.setAssignedLabel(Label.get(LABEL));
        QueueTaskFuture<FreeStyleBuild> build = job.scheduleBuild2(0);
        assertNotNull(build);
        return build;
    }

    /** One review of the queue. Jenkins ignores a suggestion made within a second of the last review. */
    private void review() throws InterruptedException {
        Thread.sleep(1100);
        Label.get(LABEL).nodeProvisioner.suggestReviewNow();
        Thread.sleep(200);
    }

    private void reviewUntilRequested() throws InterruptedException {
        for (int i = 0; i < 30 && requested() == 0; i++) {
            review();
        }
        assertEquals("the queued build asks for a machine", 1, requested());
    }

    private int requested() {
        synchronized (raas.provisionBodies) {
            return raas.provisionBodies.size();
        }
    }

    /** The one node RaaS has accepted. */
    private RaasAgent theAgent() throws InterruptedException {
        return RaasCloudTest.accepted(j);
    }

    private void connect(Node node) throws Exception {
        agents.start(j, InboundAgentRule.Options.newBuilder().name(node.getNodeName()).webSocket().build());
    }
}
