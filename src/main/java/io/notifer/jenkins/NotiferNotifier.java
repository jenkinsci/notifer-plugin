package io.notifer.jenkins;

import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import hudson.*;
import hudson.model.*;
import hudson.security.ACL;
import hudson.tasks.BuildStepDescriptor;
import hudson.tasks.BuildStepMonitor;
import hudson.tasks.Notifier;
import hudson.tasks.Publisher;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import jenkins.model.Jenkins;
import jenkins.tasks.SimpleBuildStep;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.kohsuke.stapler.verb.POST;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.IOException;
import java.io.PrintStream;
import java.util.Collections;
import java.util.List;

/**
 * Post-build action for sending notifications to Notifer.
 * Used in freestyle jobs.
 */
public class NotiferNotifier extends Notifier implements SimpleBuildStep {

    private final String credentialsId;
    private final String topic;
    private String message;
    private String title;
    private int priority = 0; // 0 = auto-detect based on result
    private String tags;
    private boolean notifySuccess = true;
    private boolean notifyFailure = true;
    private boolean notifyUnstable = true;
    private boolean notifyAborted = false;

    @DataBoundConstructor
    public NotiferNotifier(@NonNull String credentialsId, @NonNull String topic) {
        this.credentialsId = credentialsId;
        this.topic = topic;
    }

    // --- Getters ---

    @NonNull
    public String getCredentialsId() {
        return credentialsId;
    }

    @NonNull
    public String getTopic() {
        return topic;
    }

    public String getMessage() {
        return message;
    }

    public String getTitle() {
        return title;
    }

    public int getPriority() {
        return priority;
    }

    public String getTags() {
        return tags;
    }

    public boolean isNotifySuccess() {
        return notifySuccess;
    }

    public boolean isNotifyFailure() {
        return notifyFailure;
    }

    public boolean isNotifyUnstable() {
        return notifyUnstable;
    }

    public boolean isNotifyAborted() {
        return notifyAborted;
    }

    // --- Setters ---

    @DataBoundSetter
    public void setMessage(String message) {
        this.message = message;
    }

    @DataBoundSetter
    public void setTitle(String title) {
        this.title = title;
    }

    @DataBoundSetter
    public void setPriority(int priority) {
        this.priority = Math.max(0, Math.min(5, priority));
    }

    /**
     * Setter that accepts both String and List from Pipeline scripts.
     * Converts list to comma-separated string.
     */
    @DataBoundSetter
    public void setTags(Object tags) {
        if (tags == null) {
            this.tags = null;
        } else if (tags instanceof List) {
            List<?> tagList = (List<?>) tags;
            if (!tagList.isEmpty()) {
                this.tags = tagList.stream()
                    .map(Object::toString)
                    .collect(java.util.stream.Collectors.joining(","));
            } else {
                this.tags = null;
            }
        } else {
            this.tags = tags.toString();
        }
    }

    @DataBoundSetter
    public void setNotifySuccess(boolean notifySuccess) {
        this.notifySuccess = notifySuccess;
    }

    @DataBoundSetter
    public void setNotifyFailure(boolean notifyFailure) {
        this.notifyFailure = notifyFailure;
    }

    @DataBoundSetter
    public void setNotifyUnstable(boolean notifyUnstable) {
        this.notifyUnstable = notifyUnstable;
    }

    @DataBoundSetter
    public void setNotifyAborted(boolean notifyAborted) {
        this.notifyAborted = notifyAborted;
    }

    @Override
    public BuildStepMonitor getRequiredMonitorService() {
        return BuildStepMonitor.NONE;
    }

    @Override
    public void perform(@NonNull Run<?, ?> run, @NonNull FilePath workspace,
                        @NonNull EnvVars envVars, @NonNull Launcher launcher,
                        @NonNull TaskListener listener) throws InterruptedException, IOException {

        PrintStream logger = listener.getLogger();
        Result result = run.getResult();

        // Check if we should notify for this result
        if (!shouldNotify(result)) {
            logger.println("[Notifer] Skipping notification for result: " + result);
            return;
        }

        try {
            BuildNotification.send(
                    run, envVars, listener, credentialsId, topic, message, title, priority, tags);
        } catch (NotiferClient.NotiferException e) {
            logger.println("[Notifer] Failed to send notification: " + e.getMessage());
        }
    }

    private boolean shouldNotify(Result result) {
        if (result == null) {
            return notifySuccess; // Still running, treat as success
        }
        if (result == Result.SUCCESS) {
            return notifySuccess;
        }
        if (result == Result.FAILURE) {
            return notifyFailure;
        }
        if (result == Result.UNSTABLE) {
            return notifyUnstable;
        }
        if (result == Result.ABORTED) {
            return notifyAborted;
        }
        return true;
    }

    /**
     * Descriptor for the notifier.
     */
    @Extension
    public static class DescriptorImpl extends BuildStepDescriptor<Publisher> {

        @NonNull
        @Override
        public String getDisplayName() {
            return "Send Notifer Notification";
        }

        @Override
        public boolean isApplicable(Class<? extends AbstractProject> jobType) {
            return true;
        }

        // --- Form Validation ---
        // Note: credentialsId and topic use class="required" in jelly

        @POST
        public FormValidation doCheckPriority(@QueryParameter int value) {
            if (value < 0 || value > 5) {
                return FormValidation.warning("Priority should be 0 (auto) or between 1 and 5");
            }
            return FormValidation.ok();
        }

        /**
         * Fill priority dropdown.
         */
        @POST
        public ListBoxModel doFillPriorityItems() {
            return BuildNotification.priorityItems();
        }

        /**
         * Fill credentials dropdown.
         */
        @POST
        public ListBoxModel doFillCredentialsIdItems(
                @AncestorInPath Item item,
                @QueryParameter String credentialsId) {

            StandardListBoxModel result = new StandardListBoxModel();

            if (item == null) {
                if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                    return result.includeCurrentValue(credentialsId);
                }
            } else {
                if (!item.hasPermission(Item.EXTENDED_READ)
                        && !item.hasPermission(CredentialsProvider.USE_ITEM)) {
                    return result.includeCurrentValue(credentialsId);
                }
            }

            return result
                    .includeEmptyValue()
                    .includeMatchingAs(
                            item instanceof hudson.model.Queue.Task
                                    ? ((hudson.model.Queue.Task) item).getDefaultAuthentication2()
                                    : ACL.SYSTEM2,
                            item,
                            StringCredentials.class,
                            Collections.emptyList(),
                            CredentialsMatchers.always()
                    )
                    .includeCurrentValue(credentialsId);
        }
    }
}
