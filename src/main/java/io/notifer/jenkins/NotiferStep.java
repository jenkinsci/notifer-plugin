package io.notifer.jenkins;

import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import hudson.AbortException;
import hudson.EnvVars;
import hudson.Extension;
import hudson.model.Item;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.security.ACL;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.jenkinsci.plugins.workflow.steps.*;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.Serializable;
import java.util.*;

/**
 * Pipeline step for sending notifications to Notifer.
 *
 * Usage in Jenkinsfile:
 * <pre>
 * notifer(
 *     credentialsId: 'my-topic-token',
 *     topic: 'ci-notifications',
 *     message: 'Build completed',
 *     title: 'Jenkins Build',
 *     priority: 3,
 *     tags: ['jenkins', 'build']
 * )
 * </pre>
 */
public class NotiferStep extends Step implements Serializable {
    private static final long serialVersionUID = 1L;

    private final String credentialsId;
    private final String topic;
    private String message;
    private String title;
    private int priority = 0; // 0 = auto-detect based on result
    private String tags;
    private boolean failOnError = false;

    /**
     * Constructor with required parameters.
     */
    @DataBoundConstructor
    public NotiferStep(@NonNull String credentialsId, @NonNull String topic) {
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

    public boolean isFailOnError() {
        return failOnError;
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
    public void setFailOnError(boolean failOnError) {
        this.failOnError = failOnError;
    }

    @Override
    public StepExecution start(StepContext context) throws Exception {
        return new NotiferStepExecution(this, context);
    }

    /**
     * Step execution implementation.
     */
    @SuppressFBWarnings(value = "SE_TRANSIENT_FIELD_NOT_RESTORED",
            justification = "Step execution is synchronous and completes immediately, no serialization needed")
    private static class NotiferStepExecution extends SynchronousNonBlockingStepExecution<Map<String, Object>> {
        private static final long serialVersionUID = 1L;

        private final transient NotiferStep step;

        NotiferStepExecution(NotiferStep step, StepContext context) {
            super(context);
            this.step = step;
        }

        /** Returns a plain map, because the Pipeline sandbox blocks getters of plugin classes. */
        @Override
        protected Map<String, Object> run() throws Exception {
            TaskListener listener = getContext().get(TaskListener.class);
            try {
                NotiferClient.NotiferResponse response = BuildNotification.send(
                        getContext().get(Run.class),
                        getContext().get(EnvVars.class),
                        listener,
                        step.credentialsId,
                        step.topic,
                        step.message,
                        step.title,
                        step.priority,
                        step.tags);
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("id", response.getId());
                result.put("topic", response.getTopic());
                result.put("priority", response.getPriority());
                return result;
            } catch (NotiferClient.NotiferException e) {
                String errorMessage = "[Notifer] Failed to send notification: " + e.getMessage();
                if (step.failOnError) {
                    throw new AbortException(errorMessage);
                }
                listener.getLogger().println(errorMessage);
                return null;
            }
        }
    }

    /**
     * Descriptor for the step.
     */
    @Extension
    public static class DescriptorImpl extends StepDescriptor {

        @Override
        public Set<? extends Class<?>> getRequiredContext() {
            return new HashSet<>(Arrays.asList(
                    Run.class,
                    TaskListener.class,
                    EnvVars.class
            ));
        }

        @Override
        public String getFunctionName() {
            return "notifer";
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return "Send Notifer Notification";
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
