package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.model.Item;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.folder.AiContext;
import io.jenkins.plugins.aiprovider.limits.AiLimits;
import io.jenkins.plugins.aiprovider.limits.AiUsage;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Entry point for plugins that call a model.
 *
 * <p>A consuming plugin stores a provider name (or nothing, to use the default), offers
 * {@link #fillItems(String)} in its form, and calls {@link #chat(String, ChatRequest)} when it needs the model.
 * That tries the providers in the order set on the AI page and in the request's folders until one answers:</p>
 * <pre>{@code
 * ChatResponse r = AiProviders.chat(providerName, ChatRequest.builder(log).system(prompt).json(true).build());
 * listener.getLogger().println("Answered by " + r.answeredBy());
 * }</pre>
 *
 * <p>To use one provider and nothing else, call {@link #require(String)} and then {@link AiProvider#chat}.</p>
 */
public final class AiProviders {

    private static final Logger LOGGER = Logger.getLogger(AiProviders.class.getName());

    /** Pairs of provider names whose local to hosted fallback was logged, so each is logged once. */
    private static final Set<String> LOGGED_LOCAL_TO_HOSTED = ConcurrentHashMap.newKeySet();

    private AiProviders() {}

    /**
     * @param name a provider name, or {@code null} for the default provider
     */
    @NonNull
    public static Optional<AiProvider> get(@CheckForNull String name) {
        return Optional.ofNullable(AiProviderConfiguration.get().findProvider(name));
    }

    /**
     * The provider a name means for a job or folder: a name alone means one under Manage Jenkins › AI, a name with
     * a folder in front, such as {@code team-a/local}, one that folder defines. With no name, the first provider the
     * job or folder tries: its folders' preferred provider, else the first provider of its folders or the AI page.
     *
     * @param name a provider name, a name with its folder in front such as {@code team-a/local}, or {@code null}
     * @param item the job or folder, or {@code null} for the AI page alone
     */
    @NonNull
    public static Optional<AiProvider> get(@CheckForNull String name, @CheckForNull Item item) {
        return Optional.ofNullable(AiContext.of(item).find(name));
    }

    /**
     * How many requests the provider a name means for a job or folder sends at once, for callers that run requests in
     * parallel: its {@linkplain AiProvider#getEffectiveMaxConcurrentRequests() limit}, the configured one or 1 for a
     * model on a private network and 4 otherwise. More requests than this wait for a free slot.
     *
     * @param name a provider name, as for {@link #get(String, Item)}, or {@code null} for the default provider
     * @param item the job or folder, or {@code null} for the AI page alone
     * @return the limit, or 1 if there is no such provider
     */
    public static int concurrency(@CheckForNull String name, @CheckForNull Item item) {
        return get(name, item)
                .map(AiProvider::getEffectiveMaxConcurrentRequests)
                .orElse(1);
    }

    /**
     * @param item the job or folder, or {@code null} for the AI page alone
     * @throws AiProviderException with a message pointing at Manage Jenkins › AI if there is no such provider
     * @see #get(String, Item)
     */
    @NonNull
    public static AiProvider require(@CheckForNull String name, @CheckForNull Item item) throws AiProviderException {
        return get(name, item)
                .orElseThrow(() -> new AiProviderException(
                        name == null || name.isBlank()
                                ? Messages.AiProviders_NoneConfigured()
                                : Messages.AiProviders_NotFound(name)));
    }

    /**
     * @param item the job or folder, or {@code null} for the AI page alone
     * @return the providers a plugin's form can offer for a job or folder: those its folders define, nearest first,
     *     then those under Manage Jenkins › AI. A folder's provider hides one of the same name further out.
     */
    @NonNull
    public static List<AiProvider> visible(@CheckForNull Item item) {
        return AiContext.of(item).visible();
    }

    /**
     * @param name a provider name, or {@code null} for the default provider
     * @throws AiProviderException with a message pointing at Manage Jenkins › AI if there is no such provider
     */
    @NonNull
    public static AiProvider require(@CheckForNull String name) throws AiProviderException {
        return get(name)
                .orElseThrow(() -> new AiProviderException(
                        name == null || name.isBlank()
                                ? Messages.AiProviders_NoneConfigured()
                                : Messages.AiProviders_NotFound(name)));
    }

    /**
     * Sends the request to a provider, falling back to the next one in order if it cannot answer.
     *
     * <p>With no name, the providers are tried in the order listed on the AI page, leaving out those that are turned
     * off. With a name, that provider is tried; if it cannot answer, the others follow in that order only if the
     * administrator turned on falling back from a provider a plugin picked, on the AI page or in a folder.</p>
     *
     * <p>For a request about a job or folder ({@link ChatRequest.Builder#item}, or the job of
     * {@link ChatRequest.Builder#run}), the AI settings of its folders apply: their preferred provider and the
     * providers they define come first, nearest folder first, and the providers they allow, and AI turned off in
     * them, limit what is tried. A request the folders do not
     * allow, or that the AI/Use permission does not allow ({@link AiPermissions}), is refused with an
     * {@link AiPolicyException} before any provider is tried.</p>
     *
     * <p>The next provider is tried when one is {@linkplain AiProvider#isEnabled() turned off}, over a monthly
     * budget or hourly quota, still rate limiting after the retries, busy, not allowed by the data sharing settings
     * ({@link AiLimitException}), or could not be
     * reached or failed with a server error ({@link AiProviderUnavailableException}). Any other
     * {@link AiProviderException}, such as a rejected request or credentials, is thrown at once: another provider
     * would not fix it. Each attempt goes through {@link AiProvider#chat}, so it is limited and recorded as usual.</p>
     *
     * @param name a provider name, or {@code null} for the default provider
     * @return the reply, saying which provider answered and which were skipped and why
     * @throws AiLimitException if every provider tried was stopped by a limit or turned off; the message names each
     *     provider and its reason. Report it as skipped; never fail a build for it.
     * @throws AiProviderUnavailableException if every provider tried failed and at least one could not be reached
     * @throws AiProviderException if there is no such provider, or a provider rejected the request
     */
    @NonNull
    public static ChatResponse chat(@CheckForNull String name, @NonNull ChatRequest request)
            throws IOException, InterruptedException {
        AiContext context = AiContext.of(request);
        List<AiProvider> chain;
        try {
            context.checkRequest();
            chain = context.chain(name);
        } catch (AiPolicyException e) {
            AiProvider p = context.find(name);
            AiLimits.get().refused(p != null ? p.getQualifiedName() : name != null ? name.strip() : "", request);
            throw e;
        }
        if (chain.isEmpty()) {
            throw new AiProviderException(
                    name == null || name.isBlank()
                            ? Messages.AiProviders_NoneConfigured()
                            : Messages.AiProviders_NotFound(name));
        }
        if (request.apiKeyOverride() != null && chain.size() > 1) {
            // The key is for the account of the provider asked for; it must not go to another one.
            chain = List.of(chain.get(0));
        }
        List<ChatResponse.Fallback> skipped = new ArrayList<>();
        List<AiProviderException> failures = new ArrayList<>();
        for (int i = 0; i < chain.size(); i++) {
            AiProvider p = chain.get(i);
            try {
                ChatResponse r = p.chat(request);
                return skipped.isEmpty() ? r : r.withFallbacks(skipped);
            } catch (AiLimitException | AiProviderUnavailableException e) {
                if (chain.size() == 1) {
                    throw e;
                }
                skipped.add(new ChatResponse.Fallback(p.getQualifiedName(), reason(e)));
                failures.add(e);
                if (i + 1 < chain.size()) {
                    logLocalToHosted(p, chain.get(i + 1));
                }
            } catch (AiProviderException e) {
                failures.forEach(e::addSuppressed);
                throw e;
            }
        }
        String message = Messages.AiProviders_NoneAnswered(
                skipped.stream().map(ChatResponse.Fallback::toString).collect(Collectors.joining("; ")));
        AiProviderException all;
        if (failures.stream().allMatch(f -> f instanceof AiLimitException)) {
            AiLimitException first = (AiLimitException) failures.get(0);
            Duration soonest = failures.stream()
                    .map(f -> ((AiLimitException) f).getRetryAfter())
                    .filter(Objects::nonNull)
                    .min(Duration::compareTo)
                    .orElse(null);
            all = new AiLimitException(message, first.getReason(), -1, soonest);
        } else {
            all = new AiProviderUnavailableException(message, -1, null);
        }
        failures.forEach(all::addSuppressed);
        throw all;
    }

    /** Why a provider did not answer, short enough to show next to a reply. */
    static String reason(AiProviderException e) {
        if (e instanceof AiPolicyException p) {
            return p.getShortReason();
        }
        AiLimitException.Reason r = e instanceof AiLimitException l ? l.getReason() : null;
        if (e instanceof AiToolsNotSupportedException) {
            return Messages.AiProviders_Reason_NoTools();
        }
        if (r == AiLimitException.Reason.DISABLED) {
            return Messages.AiProviders_Reason_Off();
        }
        if (e instanceof AiBudgetExceededException b) {
            return b.isDaily()
                    ? Messages.AiProviders_Reason_DailyBudget()
                    : Messages.AiProviders_Reason_Budget(AiUsage.date(b.getResetsOn()));
        }
        if (r == AiLimitException.Reason.QUOTA) {
            return Messages.AiProviders_Reason_Quota();
        }
        if (r == AiLimitException.Reason.BUSY) {
            return Messages.AiProviders_Reason_Busy();
        }
        return e.getMessage();
    }

    private static void logLocalToHosted(AiProvider from, AiProvider to) {
        if (from.isLocal()
                && !to.isLocal()
                && LOGGED_LOCAL_TO_HOSTED.add(from.getQualifiedName() + "\u0000" + to.getQualifiedName())) {
            LOGGER.info(() ->
                    "The AI provider ‘" + from.getQualifiedName() + "’ on your own infrastructure could not answer,"
                            + " so the request fell back to the hosted provider ‘" + to.getQualifiedName()
                            + "’ and its prompt left your infrastructure. This is logged once.");
        }
    }

    /** How a provider is shown in a drop-down: its name and label, and whether it is turned off. */
    @Restricted(NoExternalUse.class)
    public static String item(AiProvider p) {
        String item = p.getQualifiedName() + " (" + p.getLabel() + ")";
        return p.isEnabled() ? item : Messages.AiProviders_ItemOff(item);
    }

    /**
     * Items for a provider drop-down in a consuming plugin's form, starting with "Default".
     * Providers that are turned off are listed and marked as off.
     *
     * @param current the stored value, kept in the list even if that provider was removed
     */
    @NonNull
    public static ListBoxModel fillItems(@CheckForNull String current) {
        return fillItems(current, null);
    }

    /**
     * Items for a provider drop-down in a consuming plugin's form for a job or folder, starting with "Default".
     * The providers are those {@link #visible(Item)} returns.
     *
     * @param current the stored value, kept in the list even if that provider was removed
     * @param item the job or folder, or {@code null} for the AI page alone
     */
    @NonNull
    public static ListBoxModel fillItems(@CheckForNull String current, @CheckForNull Item item) {
        AiContext context = AiContext.of(item);
        ListBoxModel m = new ListBoxModel();
        AiProvider def = context.find(null);
        m.add(
                def == null
                        ? Messages.AiProviders_DefaultNone()
                        : Messages.AiProviders_Default(
                                def.isEnabled()
                                        ? def.getQualifiedName()
                                        : Messages.AiProviders_ItemOff(def.getQualifiedName())),
                "");
        boolean found = current == null || current.isBlank();
        for (AiProvider p : context.visible()) {
            m.add(item(p), p.getQualifiedName());
            found |= p.getQualifiedName().equals(current);
        }
        if (!found) {
            m.add(current, current);
        }
        return m;
    }
}
