package io.notifer.jenkins;

import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.EnvVars;
import hudson.model.Item;
import hudson.model.Queue;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.security.ACL;
import hudson.util.ListBoxModel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;

/**
 * Builds and sends the message about one build. Shared by the Pipeline step and the post-build action.
 *
 * <p>Priorities follow Notifer's scale: 1 is the most important, 5 the least.
 */
final class BuildNotification {

    private static final Pattern TOPIC = Pattern.compile("[a-zA-Z0-9-]+");

    // Limits of the Notifer API. Longer values would be refused, so they are cut.
    static final int MAX_TITLE = 255;
    static final int MAX_MESSAGE = 4096;
    static final int MAX_TAGS = 5;
    static final int MAX_TAG = 32;

    private BuildNotification() {}

    /**
     * Send a message about the build. Empty message and title, and priority 0, are filled in from its result.
     *
     * @throws NotiferClient.NotiferException if the settings are wrong or Notifer does not accept the message
     */
    @NonNull
    static NotiferClient.NotiferResponse send(
            @NonNull Run<?, ?> run,
            @NonNull EnvVars env,
            @NonNull TaskListener listener,
            String credentialsId,
            String topic,
            String message,
            String title,
            int priority,
            String tags)
            throws NotiferClient.NotiferException {

        String token = findToken(credentialsId, run.getParent());
        if (token == null || token.isEmpty()) {
            throw new NotiferClient.NotiferException("Could not retrieve token from credentials: " + credentialsId);
        }

        String resolvedTopic = topic == null ? "" : env.expand(topic).trim();
        if (!TOPIC.matcher(resolvedTopic).matches()) {
            throw new NotiferClient.NotiferException("Invalid topic name '" + resolvedTopic
                    + "'. Use only letters, digits and hyphens.");
        }

        Result result = run.getResult();
        String resolvedMessage = isEmpty(message) ? defaultMessage(run, result) : env.expand(message);
        String resolvedTitle = isEmpty(title) ? defaultTitle(run, result) : env.expand(title);

        listener.getLogger().println("[Notifer] Sending notification to topic: " + resolvedTopic);
        NotiferClient.NotiferResponse response = new NotiferClient(token)
                .send(
                        resolvedTopic,
                        cut(resolvedMessage, MAX_MESSAGE),
                        cut(resolvedTitle, MAX_TITLE),
                        priority > 0 ? priority : priorityFor(result),
                        tagsFor(tags, result, env));
        listener.getLogger().println("[Notifer] Notification sent successfully. ID: " + response.getId());
        return response;
    }

    /** Priority for a result. The result is null while a Pipeline is running and nothing has set it. */
    static int priorityFor(@CheckForNull Result result) {
        if (result == Result.FAILURE) {
            return 2;
        }
        if (result == Result.SUCCESS) {
            return 4;
        }
        return 3;
    }

    static List<String> tagsFor(String tags, @CheckForNull Result result, EnvVars env) {
        List<String> list = new ArrayList<>();
        if (result != null) {
            list.add(result.toString().toLowerCase(Locale.ENGLISH));
        }
        list.add("jenkins");
        if (!isEmpty(tags)) {
            for (String tag : env.expand(tags).split("[,\\s]+")) {
                if (!tag.isEmpty() && list.size() < MAX_TAGS) {
                    list.add(cut(tag, MAX_TAG));
                }
            }
        }
        return list;
    }

    static String cut(String text, int max) {
        if (text.codePointCount(0, text.length()) <= max) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, max - 1)) + "\u2026";
    }

    static ListBoxModel priorityItems() {
        ListBoxModel items = new ListBoxModel();
        items.add("Auto (based on result)", "0");
        items.add("1 - Critical", "1");
        items.add("2 - High", "2");
        items.add("3 - Default", "3");
        items.add("4 - Low", "4");
        items.add("5 - Minimal", "5");
        return items;
    }

    private static String defaultMessage(Run<?, ?> run, @CheckForNull Result result) {
        String text = "Build #" + run.getNumber() + " " + status(result) + "\nJob: "
                + run.getParent().getFullDisplayName();
        String root = Jenkins.get().getRootUrl();
        return root == null ? text : text + "\nDetails: " + root + run.getUrl();
    }

    private static String defaultTitle(Run<?, ?> run, @CheckForNull Result result) {
        return "[" + status(result) + "] " + run.getParent().getDisplayName() + " #" + run.getNumber();
    }

    private static String status(@CheckForNull Result result) {
        return result == null ? "RUNNING" : result.toString();
    }

    private static boolean isEmpty(String text) {
        return text == null || text.isEmpty();
    }

    @CheckForNull
    private static String findToken(String credentialsId, Item item) {
        if (isEmpty(credentialsId)) {
            return null;
        }
        StringCredentials credentials = CredentialsMatchers.firstOrNull(
                CredentialsProvider.lookupCredentialsInItem(
                        StringCredentials.class,
                        item,
                        item instanceof Queue.Task
                                ? ((Queue.Task) item).getDefaultAuthentication2()
                                : ACL.SYSTEM2,
                        Collections.emptyList()),
                CredentialsMatchers.withId(credentialsId));
        return credentials != null ? credentials.getSecret().getPlainText() : null;
    }
}
