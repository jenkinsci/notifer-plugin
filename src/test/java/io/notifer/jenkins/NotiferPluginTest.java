package io.notifer.jenkins;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import hudson.EnvVars;
import hudson.model.FreeStyleProject;
import hudson.model.Result;
import hudson.util.Secret;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.FailureBuilder;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class NotiferPluginTest {

    private final List<JsonObject> sent = Collections.synchronizedList(new ArrayList<>());
    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    private volatile int status = 200;
    private HttpServer server;
    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI() + " " + exchange.getRequestHeaders().getFirst("X-Topic-Token"));
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            sent.add(new Gson().fromJson(body, JsonObject.class));
            byte[] answer = "{\"id\":\"msg-1\",\"topic\":\"ci\",\"priority\":3}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
        NotiferClient.baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        SystemCredentialsProvider store = SystemCredentialsProvider.getInstance();
        store.getCredentials()
                .add(new StringCredentialsImpl(CredentialsScope.GLOBAL, "token", "", Secret.fromString("tk_test")));
        store.save();
    }

    @AfterEach
    void tearDown() {
        NotiferClient.baseUrl = NotiferClient.API_URL;
        server.stop(0);
    }

    private WorkflowRun pipeline(Result expected, String script) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition(script, true));
        return j.assertBuildStatus(expected, job.scheduleBuild2(0));
    }

    private static String declarative(String step) {
        return "pipeline { agent any\n stages { stage('a') { steps { " + step + " } } }\n"
                + " post { always { notifer(credentialsId: 'token', topic: 'ci') } } }";
    }

    private int priority() {
        assertEquals(1, sent.size());
        return sent.get(0).get("priority").getAsInt();
    }

    @Test
    void failedPipelineIsMoreImportantThanSuccessfulOne() throws Exception {
        pipeline(Result.FAILURE, declarative("error 'boom'"));
        assertEquals(2, priority());
        assertTrue(sent.get(0).get("title").getAsString().startsWith("[FAILURE]"));
        assertEquals(List.of("/ci tk_test"), requests);

        sent.clear();
        pipeline(Result.SUCCESS, declarative("echo 'ok'"));
        assertEquals(4, priority());
    }

    @Test
    void scriptedPipelineThatSetsTheResultReportsFailure() throws Exception {
        pipeline(
                Result.FAILURE,
                "node { try { error 'boom' } catch (e) { currentBuild.result = 'FAILURE'\n"
                        + " notifer(credentialsId: 'token', topic: 'ci'); throw e } }");
        assertEquals(2, priority());
    }

    @Test
    void unknownResultHasDefaultPriority() throws Exception {
        pipeline(Result.SUCCESS, "node { notifer(credentialsId: 'token', topic: 'ci') }");
        assertEquals(3, priority());
    }

    @Test
    void chosenPriorityIsSentUnchanged() throws Exception {
        pipeline(Result.SUCCESS, "node { notifer(credentialsId: 'token', topic: 'ci', message: 'm', priority: 1) }");
        assertEquals(1, priority());
    }

    @Test
    void sandboxedPipelineCanReadTheMessageId() throws Exception {
        WorkflowRun run = pipeline(
                Result.SUCCESS,
                "node { def r = notifer(credentialsId: 'token', topic: 'ci', message: 'm'); echo \"got ${r.id}\" }");
        j.assertLogContains("got msg-1", run);
    }

    @Test
    void wrongSettingsDoNotFailTheBuild() throws Exception {
        WorkflowRun run = pipeline(
                Result.SUCCESS,
                "node { notifer(credentialsId: 'missing', topic: 'ci')\n"
                        + " notifer(credentialsId: 'token', topic: 'feature/a b') }");
        j.assertLogContains("Could not retrieve token from credentials: missing", run);
        j.assertLogContains("Invalid topic name 'feature/a b'", run);
        assertTrue(sent.isEmpty());
    }

    @Test
    void failOnErrorFailsTheBuild() throws Exception {
        pipeline(Result.FAILURE, "node { notifer(credentialsId: 'missing', topic: 'ci', failOnError: true) }");
        status = 403;
        WorkflowRun run =
                pipeline(Result.FAILURE, "node { notifer(credentialsId: 'token', topic: 'ci', failOnError: true) }");
        j.assertLogContains("status 403", run);
    }

    @Test
    void freestyleJobSendsAfterFailure() throws Exception {
        FreeStyleProject job = j.createFreeStyleProject("nightly");
        job.getBuildersList().add(new FailureBuilder());
        job.getPublishersList().add(new NotiferNotifier("token", "ci"));
        j.buildAndAssertStatus(Result.FAILURE, job);
        assertEquals(2, priority());
        assertEquals("[FAILURE] nightly #1", sent.get(0).get("title").getAsString());
    }

    @Test
    void freestyleFormKeepsSettings() throws Exception {
        FreeStyleProject job = j.createFreeStyleProject();
        NotiferNotifier before = new NotiferNotifier("token", "ci");
        before.setPriority(1);
        before.setNotifySuccess(false);
        job.getPublishersList().add(before);
        j.configRoundtrip(job);
        NotiferNotifier after = job.getPublishersList().get(NotiferNotifier.class);
        assertEquals("token", after.getCredentialsId());
        assertEquals("ci", after.getTopic());
        assertEquals(1, after.getPriority());
        assertFalse(after.isNotifySuccess());
    }

    @Test
    void valuesAreCutToNotiferLimits() {
        assertEquals("abc", BuildNotification.cut("abc", 3));
        assertEquals("ab\u2026", BuildNotification.cut("abcd", 3));
        List<String> tags = BuildNotification.tagsFor("a, b c,d," + "x".repeat(40), Result.SUCCESS, new EnvVars());
        assertEquals(List.of("success", "jenkins", "a", "b", "c"), tags);
        assertEquals(
                BuildNotification.MAX_TAG,
                BuildNotification.tagsFor("x".repeat(40), null, new EnvVars()).get(1).length());
    }
}
