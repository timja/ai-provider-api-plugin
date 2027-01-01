package io.jenkins.plugins.aiprovider.provider.bedrock;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.ProxyConfiguration;
import hudson.Util;
import hudson.util.Secret;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.Messages;
import java.net.URI;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.http.ContentStreamProvider;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.SignedRequest;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.auth.StsAssumeRoleCredentialsProvider;
import software.amazon.awssdk.services.sts.model.AssumeRoleRequest;

/**
 * Signs Amazon Bedrock requests with AWS Signature Version 4, with an AWS credential of the AWS Credentials plugin or
 * the controller's AWS identity from the default credentials chain, or a role assumed with either. Only loaded when the AWS SDK plugin is installed.
 */
final class BedrockSigner {

    static final String ROLE_SESSION_NAME = "jenkins-ai-provider";

    private final AwsCredentialsProvider credentials;
    private final String region;

    /**
     * @param identity the AWS identity to sign with or to assume the role with, or {@code null} for the controller's
     *     own from the default credentials chain
     */
    BedrockSigner(@NonNull String region, @CheckForNull String roleArn, @CheckForNull Object identity) {
        this.region = region;
        AwsCredentialsProvider base = identity instanceof AwsCredentialsProvider p
                ? p
                : DefaultCredentialsProvider.builder().build();
        this.credentials = roleArn == null ? base : assumeRole(roleArn, base);
    }

    private AwsCredentialsProvider assumeRole(String roleArn, AwsCredentialsProvider base) {
        StsClient sts = StsClient.builder()
                .httpClientBuilder(httpClient())
                .region(Region.of(region))
                .credentialsProvider(base)
                .build();
        return StsAssumeRoleCredentialsProvider.builder()
                .stsClient(sts)
                .refreshRequest(AssumeRoleRequest.builder()
                        .roleArn(roleArn)
                        .roleSessionName(ROLE_SESSION_NAME)
                        .build())
                .build();
    }

    /**
     * The headers that sign a POST of {@code body} to {@code uri}, without {@code Host}, which the HTTP client sets
     * itself to the same value.
     *
     * @param service the signing name, {@code bedrock}
     */
    @NonNull
    Map<String, String> sign(@NonNull URI uri, @NonNull String service, @CheckForNull String body)
            throws AiProviderException {
        SdkHttpRequest request = SdkHttpRequest.builder()
                .uri(uri)
                .method(body == null ? SdkHttpMethod.GET : SdkHttpMethod.POST)
                .build();
        SignedRequest signed;
        try {
            signed = AwsV4HttpSigner.create().sign(r -> {
                r.identity(credentials.resolveCredentials())
                        .request(request)
                        .putProperty(AwsV4HttpSigner.SERVICE_SIGNING_NAME, service)
                        .putProperty(AwsV4HttpSigner.REGION_NAME, region);
                if (body != null) {
                    r.payload(ContentStreamProvider.fromUtf8String(body));
                }
            });
        } catch (SdkException e) {
            throw new AiProviderException(Messages.BedrockProvider_NoCredentials(e.getMessage()), -1, e);
        }
        Map<String, String> headers = new LinkedHashMap<>();
        signed.request().headers().forEach((name, values) -> {
            if (!name.equalsIgnoreCase("Host") && !values.isEmpty()) {
                headers.put(name, values.get(0));
            }
        });
        return headers;
    }

    private static ApacheHttpClient.Builder httpClient() {
        ApacheHttpClient.Builder b = ApacheHttpClient.builder();
        Jenkins j = Jenkins.getInstanceOrNull();
        software.amazon.awssdk.http.apache.ProxyConfiguration proxy = proxy(j != null ? j.getProxy() : null);
        if (proxy != null) {
            b.proxyConfiguration(proxy);
        }
        return b;
    }

    /** The Jenkins proxy for the AWS SDK's HTTP client, which does not read it itself. */
    @CheckForNull
    static software.amazon.awssdk.http.apache.ProxyConfiguration proxy(@CheckForNull ProxyConfiguration jenkins) {
        if (jenkins == null || Util.fixEmptyAndTrim(jenkins.getName()) == null) {
            return null;
        }
        var b = software.amazon.awssdk.http.apache.ProxyConfiguration.builder()
                .endpoint(URI.create("http://" + jenkins.getName() + ":" + jenkins.getPort()));
        String user = Util.fixEmptyAndTrim(jenkins.getUserName());
        if (user != null) {
            b.username(user);
            b.password(Secret.toString(jenkins.getSecretPassword()));
        }
        Set<String> noProxy = noProxyHosts(jenkins.getNoProxyHost());
        if (!noProxy.isEmpty()) {
            b.nonProxyHosts(noProxy);
        }
        return b.build();
    }

    /** Jenkins' no-proxy globs as the regular expressions the AWS SDK matches hosts with. */
    static Set<String> noProxyHosts(@CheckForNull String noProxyHost) {
        String value = Util.fixEmptyAndTrim(noProxyHost);
        if (value == null) {
            return Set.of();
        }
        List<String> globs = Arrays.stream(value.split("[\\s,|]+"))
                .map(Util::fixEmptyAndTrim)
                .filter(h -> h != null)
                .toList();
        return globs.stream().map(g -> g.replace(".", "\\.").replace("*", ".*")).collect(Collectors.toSet());
    }
}
