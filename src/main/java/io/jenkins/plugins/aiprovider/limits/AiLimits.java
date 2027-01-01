package io.jenkins.plugins.aiprovider.limits;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.Util;
import io.jenkins.plugins.aiprovider.AiBudgetExceededException;
import io.jenkins.plugins.aiprovider.AiLimitException;
import io.jenkins.plugins.aiprovider.AiPolicyException;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.AiProviders;
import io.jenkins.plugins.aiprovider.AiUsageListener;
import io.jenkins.plugins.aiprovider.AiUsageRecord;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.Messages;
import io.jenkins.plugins.aiprovider.Secrets;
import io.jenkins.plugins.aiprovider.folder.AiContext;
import io.jenkins.plugins.aiprovider.policy.AiDataPolicy;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Enforces each provider's limits on {@link AiProvider#chat} and records every call in {@link AiUsage}.
 * State is kept in memory by provider name, so it survives saving the configuration but not a restart.
 *
 * <ul>
 * <li>Turned off: a provider that is not {@linkplain AiProvider#isEnabled() enabled} is only called by Test
 *     connection.</li>
 * <li>Folders and permission: a request that the folders of its job do not allow, or that the AI/Use permission
 *     does not allow, is never sent; see {@link AiContext}.</li>
 * <li>Data sharing: a request {@link AiDataPolicy} does not allow is never sent, and its filters mask the prompt if
 *     it asks for that.</li>
 * <li>Daily and monthly budgets: checked by {@link AiUsage#checkBudget}, from the totals it saves across restarts.
 *     Requests already running when a budget is reached still finish, so a month can end slightly over it.</li>
 * <li>Concurrency: at most {@link AiProvider#getEffectiveMaxConcurrentRequests()} requests run at once.
 *     Others wait in a fair queue for up to the provider's timeout, then fail with {@link AiLimitException.Reason#BUSY}.</li>
 * <li>Test connection is not refused by the quotas and budgets, and does not count towards them.</li>
 * <li>A request that brings its own API key ({@link ChatRequest.Builder#apiKeyOverride}) is held to the request
 *     quotas and budgets and the concurrency limit, which protect the provider and the controller, but not to the
 *     token and spending ones: its tokens are not the provider account's, and do not count towards them.</li>
 * <li>Quotas: requests and tokens per hour, over a sliding window of the last hour. A request counts when it
 *     is admitted; its tokens count once it has been answered.</li>
 * </ul>
 */
@Extension
@Restricted(NoExternalUse.class)
public class AiLimits {

    static final Duration WINDOW = Duration.ofHours(1);

    /** The most requests remembered per provider for the quota window. */
    static final int MAX_WINDOW_ENTRIES = 50_000;

    volatile Clock clock = Clock.systemUTC();

    /** How long a request may wait for a slot; {@code null} for the provider's timeout. Set in tests. */
    @CheckForNull
    volatile Duration maxQueueWait;

    private final Map<String, Gate> gates = new ConcurrentHashMap<>();
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    public static AiLimits get() {
        return ExtensionList.lookupSingleton(AiLimits.class);
    }

    /** The request slots of one provider. */
    static final class Gate {
        final int max;
        final Semaphore permits;

        Gate(int max) {
            this.max = max;
            this.permits = new Semaphore(max, true);
        }

        int active() {
            return Math.max(0, max - permits.availablePermits());
        }

        int waiting() {
            return permits.getQueueLength();
        }
    }

    private static final class Entry {
        final long at;
        long tokens;

        Entry(long at) {
            this.at = at;
        }
    }

    /** The requests of one provider in the last hour. */
    static final class Window {
        private final ArrayDeque<Entry> entries = new ArrayDeque<>();

        private void prune(long now) {
            long cutoff = now - WINDOW.toMillis();
            while (!entries.isEmpty() && entries.peekFirst().at <= cutoff) {
                entries.removeFirst();
            }
        }

        synchronized Entry admit(
                String name, long now, @CheckForNull Integer maxRequests, @CheckForNull Integer maxTokens)
                throws AiLimitException {
            prune(now);
            if (maxRequests != null && entries.size() >= maxRequests) {
                Duration after = Duration.ofMillis(entries.peekFirst().at + WINDOW.toMillis() - now);
                throw new AiLimitException(
                        Messages.AiLimits_RequestQuota(name, maxRequests, Util.getTimeSpanString(after.toMillis())),
                        AiLimitException.Reason.QUOTA,
                        -1,
                        after);
            }
            if (maxTokens != null) {
                long total = tokens();
                if (total >= maxTokens) {
                    long at = now;
                    for (Entry e : entries) {
                        if (total < maxTokens) {
                            break;
                        }
                        total -= e.tokens;
                        at = e.at + WINDOW.toMillis();
                    }
                    Duration after = Duration.ofMillis(Math.max(0, at - now));
                    throw new AiLimitException(
                            Messages.AiLimits_TokenQuota(name, maxTokens, Util.getTimeSpanString(after.toMillis())),
                            AiLimitException.Reason.QUOTA,
                            -1,
                            after);
                }
            }
            Entry e = new Entry(now);
            entries.addLast(e);
            if (entries.size() > MAX_WINDOW_ENTRIES) {
                entries.removeFirst();
            }
            return e;
        }

        synchronized void release(Entry e) {
            entries.remove(e);
        }

        synchronized void used(Entry e, long tokens) {
            e.tokens = tokens;
        }

        private long tokens() {
            long sum = 0;
            for (Entry e : entries) {
                sum += e.tokens;
            }
            return sum;
        }

        synchronized int requests(long now) {
            prune(now);
            return entries.size();
        }

        synchronized long tokens(long now) {
            prune(now);
            return tokens();
        }
    }

    private static String key(AiProvider provider) {
        return provider.getName() != null ? provider.getQualifiedName() : "";
    }

    Gate gate(AiProvider provider) {
        int max = provider.getEffectiveMaxConcurrentRequests();
        // A changed limit takes effect for new requests; requests already running finish on the old slots.
        return gates.compute(key(provider), (k, g) -> g != null && g.max == max ? g : new Gate(max));
    }

    @CheckForNull
    Gate existingGate(String name) {
        return gates.get(name);
    }

    Window window(String name) {
        return windows.computeIfAbsent(name, k -> new Window());
    }

    /** Requests admitted for the provider in the last hour. */
    int requestsInWindow(String name) {
        Window w = windows.get(name);
        return w == null ? 0 : w.requests(clock.millis());
    }

    /** Tokens used by the provider's requests answered in the last hour. */
    long tokensInWindow(String name) {
        Window w = windows.get(name);
        return w == null ? 0 : w.tokens(clock.millis());
    }

    @NonNull
    public ChatResponse call(@NonNull AiProvider provider, @NonNull ChatRequest request)
            throws IOException, InterruptedException {
        return call(provider, request, false);
    }

    /** Records a request that {@link AiProviders#chat} refused before trying any provider. */
    public void refused(@NonNull String provider, @NonNull ChatRequest request) {
        String user = request.userId() != null
                ? request.userId()
                : Jenkins.getAuthentication2().getName();
        AiUsageRecord r = new AiUsageRecord(
                clock.instant(),
                provider,
                null,
                AiUsageRecord.Outcome.BLOCKED,
                null,
                null,
                Duration.ZERO,
                Duration.ZERO,
                Util.fixEmptyAndTrim(request.purpose()),
                user,
                Util.fixEmptyAndTrim(request.runId()),
                0,
                false,
                request.apiKeyOverride() != null);
        AiUsage.get().add(r);
        AiUsageListener.fire(r);
    }

    /**
     * @param test whether this is Test connection, which is neither refused by nor counted towards the quotas and
     *     budgets, works on a provider that is turned off, and is left out of the usage totals; the data sharing
     *     settings and the concurrency limit still apply
     */
    @NonNull
    public ChatResponse call(@NonNull AiProvider provider, @NonNull ChatRequest request, boolean test)
            throws IOException, InterruptedException {
        String name = key(provider);
        String user = request.userId() != null
                ? request.userId()
                : Jenkins.getAuthentication2().getName();
        Instant start = clock.instant();
        long started = System.nanoTime();
        boolean ownKey = request.apiKeyOverride() != null;
        if (!provider.isEnabled() && !test) {
            record(provider, request, test, user, start, started, AiUsageRecord.Outcome.OFF, null, Duration.ZERO);
            throw new AiLimitException(Messages.AiLimits_Off(name), AiLimitException.Reason.DISABLED, -1, null);
        }
        if (!test) {
            try {
                AiContext context = AiContext.of(request);
                context.checkRequest();
                context.checkProvider(provider);
            } catch (AiPolicyException e) {
                record(
                        provider,
                        request,
                        test,
                        user,
                        start,
                        started,
                        AiUsageRecord.Outcome.BLOCKED,
                        null,
                        Duration.ZERO);
                throw e;
            }
        }
        AiDataPolicy policy = AiDataPolicy.get();
        try {
            policy.checkProvider(provider, request);
        } catch (AiPolicyException e) {
            record(provider, request, test, user, start, started, AiUsageRecord.Outcome.BLOCKED, null, Duration.ZERO);
            throw e;
        }
        AiDataPolicy.Masked masked;
        try {
            masked = policy.mask(request, provider);
        } catch (AiProviderException e) {
            record(provider, request, test, user, start, started, AiUsageRecord.Outcome.ERROR, null, Duration.ZERO);
            throw e;
        }
        try {
            if (!test) {
                AiUsage.get().checkBudget(provider, request.apiKeyOverride() != null);
            }
        } catch (AiBudgetExceededException e) {
            record(provider, request, test, user, start, started, AiUsageRecord.Outcome.BUDGET, null, Duration.ZERO);
            throw e;
        }
        Window window = window(name);
        Entry entry;
        try {
            entry = test
                    ? null
                    : window.admit(
                            name,
                            start.toEpochMilli(),
                            provider.getRequestsPerHour(),
                            // The tokens of a request with its own key are not the provider account's.
                            ownKey ? null : provider.getTokensPerHour());
        } catch (AiLimitException e) {
            record(provider, request, test, user, start, started, AiUsageRecord.Outcome.QUOTA, null, Duration.ZERO);
            throw e;
        }
        Gate gate = gate(provider);
        Duration configuredWait = maxQueueWait;
        Duration maxWait = configuredWait != null ? configuredWait : provider.getTimeout();
        boolean acquired;
        try {
            acquired = gate.permits.tryAcquire(maxWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            release(window, entry);
            throw e;
        }
        Duration waited = Duration.ofNanos(System.nanoTime() - started);
        if (!acquired) {
            release(window, entry);
            record(
                    provider,
                    request,
                    test,
                    user,
                    start,
                    started,
                    AiUsageRecord.Outcome.BUSY,
                    null,
                    waited,
                    masked.count());
            throw new AiLimitException(
                    Messages.AiLimits_Busy(name, gate.max, Math.max(1, maxWait.toSeconds())),
                    AiLimitException.Reason.BUSY,
                    -1,
                    null);
        }
        AiUsageRecord.Outcome outcome = AiUsageRecord.Outcome.ERROR;
        ChatResponse response = null;
        try {
            ChatRequest sent = provider.supportsConversations()
                    ? masked.request()
                    : masked.request().flattened();
            response = Secrets.with(
                            Secrets.Context.of(provider, sent),
                            () -> Secrets.withApiKey(sent.apiKeyOverride(), () -> AiProvider.send(provider, sent)))
                    .from(provider);
            outcome = AiUsageRecord.Outcome.OK;
            Integer in = response.inputTokens();
            Integer out = response.outputTokens();
            if (entry != null && !ownKey) {
                window.used(entry, (in != null ? in : 0L) + (out != null ? out : 0L));
            }
            return response;
        } catch (AiLimitException e) {
            outcome = switch (e.getReason()) {
                case QUOTA ->
                    e instanceof AiBudgetExceededException ? AiUsageRecord.Outcome.BUDGET : AiUsageRecord.Outcome.QUOTA;
                case BUSY -> AiUsageRecord.Outcome.BUSY;
                case DISABLED -> AiUsageRecord.Outcome.OFF;
                case RATE_LIMITED -> AiUsageRecord.Outcome.RATE_LIMITED;
                case NOT_ALLOWED -> AiUsageRecord.Outcome.BLOCKED;
            };
            throw e;
        } finally {
            gate.permits.release();
            record(provider, request, test, user, start, started, outcome, response, waited, masked.count());
        }
    }

    private static void release(Window window, @CheckForNull Entry entry) {
        if (entry != null) {
            window.release(entry);
        }
    }

    private void record(
            AiProvider provider,
            ChatRequest request,
            boolean test,
            String user,
            Instant start,
            long started,
            AiUsageRecord.Outcome outcome,
            @CheckForNull ChatResponse response,
            Duration waited) {
        record(provider, request, test, user, start, started, outcome, response, waited, 0);
    }

    private void record(
            AiProvider provider,
            ChatRequest request,
            boolean test,
            String user,
            Instant start,
            long started,
            AiUsageRecord.Outcome outcome,
            @CheckForNull ChatResponse response,
            Duration waited,
            int masked) {
        AiUsageRecord r = new AiUsageRecord(
                start,
                key(provider),
                response != null && response.model() != null ? response.model() : provider.getModel(),
                outcome,
                response != null ? response.inputTokens() : null,
                response != null ? response.outputTokens() : null,
                Duration.ofNanos(System.nanoTime() - started),
                waited,
                Util.fixEmptyAndTrim(request.purpose()),
                user,
                Util.fixEmptyAndTrim(request.runId()),
                masked,
                test,
                request.apiKeyOverride() != null);
        AiUsage.get().add(r);
        AiUsageListener.fire(r);
    }
}
