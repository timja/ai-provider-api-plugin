package io.jenkins.plugins.aiprovider.provider.bedrock;

import com.cloudbees.jenkins.plugins.awscredentials.AmazonWebServicesCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.model.Item;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.aiprovider.AiProviderDescriptor;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.Secrets;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;

/** AWS credentials of the AWS Credentials plugin for Amazon Bedrock. Only loaded when that plugin is installed. */
final class BedrockAwsCredentials {

    static final String PLUGIN = "aws-credentials";

    private BedrockAwsCredentials() {}

    /** The AWS credential with that ID. */
    @CheckForNull
    static AwsCredentialsProvider find(@NonNull String credentialsId) throws AiProviderException {
        return Secrets.credentials(credentialsId, AmazonWebServicesCredentials.class, "AWS credential");
    }

    static ListBoxModel items(@CheckForNull Item item, String credentialsId) {
        return AiProviderDescriptor.credentialsItems(item, credentialsId, AmazonWebServicesCredentials.class);
    }
}
