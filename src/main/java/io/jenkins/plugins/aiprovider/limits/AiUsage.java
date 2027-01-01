package io.jenkins.plugins.aiprovider.limits;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.XmlFile;
import hudson.init.Terminator;
import io.jenkins.plugins.aiprovider.AiBudgetExceededException;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiUsageListener;
import io.jenkins.plugins.aiprovider.AiUsageRecord;
import io.jenkins.plugins.aiprovider.Messages;
import io.jenkins.plugins.aiprovider.config.AiProviderConfiguration;
import io.jenkins.plugins.aiprovider.folder.AiFolders;
import java.io.File;
import java.io.IOException;
import java.net.http.HttpHeaders;
import java.text.DecimalFormat;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.util.Timer;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.DoNotUse;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Recent calls of {@link AiProvider#chat}, for the View usage dialog of the AI page and the monthly budgets.
 *
 * <p>The last {@value #MAX_RECENT} calls, and totals per day for the last {@value #DAYS} days by provider and by
 * purpose, are kept in memory only. Totals per provider for the current and the previous calendar month are saved
 * in {@code JENKINS_HOME}, at most every {@link #SAVE_DELAY} and when Jenkins stops, so the monthly budgets
 * survive a restart. Months follow the {@linkplain #clock clock}'s time zone: the controller's default time zone.
 * {@link AiUsageListener} is the way to keep usage elsewhere.</p>
 */
@Extension
@Restricted(NoExternalUse.class)
public class AiUsage {

    static final int MAX_RECENT = 200;
    static final int SHOWN_RECENT = 20;
    static final int DAYS = 7;

    private static final Logger LOGGER = Logger.getLogger(AiUsage.class.getName());

    /** The longest monthly totals wait to be saved after a call. */
    static final Duration SAVE_DELAY = Duration.ofSeconds(30);

    /** The controller's default time zone, which decides where months start. Replaced in tests. */
    volatile Clock clock = Clock.systemDefaultZone();

    private final ArrayDeque<AiUsageRecord> recent = new ArrayDeque<>();
    private final TreeMap<LocalDate, Map<String, Totals>> byProvider = new TreeMap<>();
    private final TreeMap<LocalDate, Map<String, Totals>> byPurpose = new TreeMap<>();
    private final Map<String, ServerLimits> serverLimits = new ConcurrentHashMap<>();
    /** Totals per provider for the current and the previous calendar month, by month such as {@code 2026-12}. */
    private final TreeMap<String, Map<String, Totals>> byMonth = new TreeMap<>();

    private final AtomicBoolean saveScheduled = new AtomicBoolean();

    public AiUsage() {
        load();
    }

    public static AiUsage get() {
        return ExtensionList.lookupSingleton(AiUsage.class);
    }

    /** Counts for one provider or purpose on one day, or for one provider in one month. */
    public static final class Totals {
        long requests;
        long notAnswered;
        /** Requests that reached the server, which count towards the monthly request budget. */
        public long sent;

        public long tokens;
        long inputTokens;
        long outputTokens;

        /** Requests made with an API key the request brought, whose tokens are not in the totals above. */
        public long ownKey;

        void add(AiUsageRecord r) {
            requests++;
            if (r.outcome() != AiUsageRecord.Outcome.OK) {
                notAnswered++;
            }
            if (r.outcome().sent()) {
                sent++;
            }
            if (r.ownKey()) {
                ownKey++;
                return;
            }
            tokens += r.totalTokens();
            Integer in = r.inputTokens();
            Integer out = r.outputTokens();
            inputTokens += in != null ? in : 0;
            outputTokens += out != null ? out : 0;
        }

        void add(Totals t) {
            requests += t.requests;
            notAnswered += t.notAnswered;
            sent += t.sent;
            ownKey += t.ownKey;
            tokens += t.tokens;
            inputTokens += t.inputTokens;
            outputTokens += t.outputTokens;
        }
    }

    /** What is saved in {@code JENKINS_HOME}. */
    static final class Saved {
        TreeMap<String, Map<String, Totals>> months = new TreeMap<>();
        /** Totals per provider for the last {@link #DAYS} days, by day such as {@code 2026-12-31}. */
        TreeMap<String, Map<String, Totals>> days = new TreeMap<>();
    }

    /** The file the totals are saved in, named after this class. */
    @CheckForNull
    private static XmlFile file() {
        Jenkins j = Jenkins.getInstanceOrNull();
        return j == null
                ? null
                : new XmlFile(Jenkins.XSTREAM2, new File(j.getRootDir(), AiUsage.class.getName() + ".xml"));
    }

    private void load() {
        XmlFile f = file();
        if (f == null || !f.exists()) {
            return;
        }
        try {
            Saved saved = (Saved) f.read();
            synchronized (this) {
                if (saved.months != null) {
                    saved.months.forEach((month, providers) -> {
                        if (providers != null) {
                            byMonth.put(month, new HashMap<>(providers));
                        }
                    });
                }
                if (saved.days != null) {
                    saved.days.forEach((day, providers) -> {
                        if (providers != null) {
                            byProvider.put(LocalDate.parse(day), new HashMap<>(providers));
                        }
                    });
                }
                pruneMonths();
                byProvider.headMap(LocalDate.now(clock).minusDays(DAYS - 1)).clear();
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.log(Level.WARNING, "Could not load the monthly AI usage from " + f, e);
        }
    }

    /** Saves the monthly totals now. */
    void save() {
        saveScheduled.set(false);
        XmlFile f = file();
        if (f == null) {
            return;
        }
        Saved saved = new Saved();
        synchronized (this) {
            byMonth.forEach((month, providers) -> {
                Map<String, Totals> copy = new HashMap<>();
                providers.forEach((name, t) -> {
                    Totals c = new Totals();
                    c.add(t);
                    copy.put(name, c);
                });
                saved.months.put(month, copy);
            });
            byProvider.forEach((day, providers) -> saved.days.put(day.toString(), copyOf(providers)));
        }
        try {
            f.write(saved);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Could not save the monthly AI usage to " + f, e);
        }
    }

    private static Map<String, Totals> copyOf(Map<String, Totals> totals) {
        Map<String, Totals> copy = new HashMap<>();
        totals.forEach((name, t) -> {
            Totals c = new Totals();
            c.add(t);
            copy.put(name, c);
        });
        return copy;
    }

    private void scheduleSave() {
        if (saveScheduled.compareAndSet(false, true)) {
            Timer.get().schedule(this::save, SAVE_DELAY.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    @Terminator
    @Restricted(DoNotUse.class)
    public static void saveOnShutdown() {
        AiUsage usage = ExtensionList.lookup(AiUsage.class).get(AiUsage.class);
        if (usage != null && usage.saveScheduled.get()) {
            usage.save();
        }
    }

    private void pruneMonths() {
        byMonth.headMap(YearMonth.now(clock).minusMonths(1).toString()).clear();
    }

    /**
     * The rate limits a provider's server reported on its last answer, from {@code anthropic-ratelimit-*} or
     * OpenAI's {@code x-ratelimit-*} headers.
     */
    record ServerLimits(
            @CheckForNull Long requestsRemaining,
            @CheckForNull Long requestsLimit,
            @CheckForNull Long tokensRemaining,
            @CheckForNull Long tokensLimit,
            @NonNull Instant seen) {

        @CheckForNull
        static ServerLimits from(HttpHeaders h, Instant now) {
            Long rr = header(h, "anthropic-ratelimit-requests-remaining", "x-ratelimit-remaining-requests");
            Long rl = header(h, "anthropic-ratelimit-requests-limit", "x-ratelimit-limit-requests");
            Long tr = header(h, "anthropic-ratelimit-tokens-remaining", "x-ratelimit-remaining-tokens");
            Long tl = header(h, "anthropic-ratelimit-tokens-limit", "x-ratelimit-limit-tokens");
            if (rr == null && rl == null && tr == null && tl == null) {
                return null;
            }
            return new ServerLimits(rr, rl, tr, tl, now);
        }

        @CheckForNull
        private static Long header(HttpHeaders h, String... names) {
            for (String n : names) {
                OptionalLong v = h.firstValueAsLong(n);
                if (v.isPresent()) {
                    return v.getAsLong();
                }
            }
            return null;
        }

        public String describe() {
            List<String> parts = new ArrayList<>();
            if (requestsRemaining != null) {
                parts.add(
                        requestsLimit != null
                                ? Messages.AiUsage_RequestsLeftOf(number(requestsRemaining), number(requestsLimit))
                                : Messages.AiUsage_RequestsLeft(number(requestsRemaining)));
            }
            if (tokensRemaining != null) {
                parts.add(
                        tokensLimit != null
                                ? Messages.AiUsage_TokensLeftOf(number(tokensRemaining), number(tokensLimit))
                                : Messages.AiUsage_TokensLeft(number(tokensRemaining)));
            }
            return String.join(" · ", parts);
        }
    }

    void add(AiUsageRecord r) {
        LocalDate day = LocalDate.ofInstant(r.time(), clock.getZone());
        synchronized (this) {
            recent.addLast(r);
            while (recent.size() > MAX_RECENT) {
                recent.removeFirst();
            }
            if (r.test()) {
                return;
            }
            byProvider
                    .computeIfAbsent(day, d -> new HashMap<>())
                    .computeIfAbsent(r.provider(), p -> new Totals())
                    .add(r);
            byPurpose
                    .computeIfAbsent(day, d -> new HashMap<>())
                    .computeIfAbsent(purposeKey(r.purpose()), p -> new Totals())
                    .add(r);
            byMonth.computeIfAbsent(YearMonth.from(day).toString(), m -> new HashMap<>())
                    .computeIfAbsent(r.provider(), p -> new Totals())
                    .add(r);
            pruneMonths();
            LocalDate oldest = LocalDate.now(clock).minusDays(DAYS - 1);
            byProvider.headMap(oldest).clear();
            byPurpose.headMap(oldest).clear();
        }
        if (Jenkins.getInstanceOrNull() != null) {
            scheduleSave();
        }
    }

    /**
     * Refuses the request if a daily or monthly budget of the provider is reached; a monthly one first, as it
     * lasts longer.
     *
     * @throws AiBudgetExceededException until the next day or month starts
     */
    void checkBudget(AiProvider provider) throws AiBudgetExceededException {
        checkBudget(provider, false);
    }

    /**
     * @param ownKey whether the request brings its own API key, so that only the request budgets apply to it: the
     *     token and spending budgets are for the provider's own account
     */
    void checkBudget(AiProvider provider, boolean ownKey) throws AiBudgetExceededException {
        checkMonthlyBudget(provider, ownKey);
        checkDailyBudget(provider, ownKey);
    }

    /**
     * @throws AiBudgetExceededException until midnight
     */
    private void checkDailyBudget(AiProvider provider, boolean ownKey) throws AiBudgetExceededException {
        Long maxRequests = provider.getRequestsPerDay();
        Long maxTokens = ownKey ? null : provider.getTokensPerDay();
        Double maxCost = ownKey ? null : provider.getCostPerDay();
        if (maxRequests == null && maxTokens == null && (maxCost == null || !provider.hasPrices())) {
            return;
        }
        String name = provider.getName() != null ? provider.getQualifiedName() : "";
        Totals t = todayTotals(name);
        String message = null;
        if (maxRequests != null && t.sent >= maxRequests) {
            message = Messages.AiUsage_DailyRequestBudget(name, number(maxRequests));
        } else if (maxTokens != null && t.tokens >= maxTokens) {
            message = Messages.AiUsage_DailyTokenBudget(name, number(maxTokens));
        } else if (maxCost != null
                && provider.hasPrices()
                && provider.estimateCost(t.inputTokens, t.outputTokens) >= maxCost) {
            message = Messages.AiUsage_DailyCostBudget(name, money(maxCost));
        }
        if (message != null) {
            LocalDate resets = LocalDate.now(clock).plusDays(1);
            throw new AiBudgetExceededException(
                    message, Duration.between(clock.instant(), resets.atStartOfDay(clock.getZone())), resets, true);
        }
    }

    /**
     * @throws AiBudgetExceededException until the next month starts
     */
    private void checkMonthlyBudget(AiProvider provider, boolean ownKey) throws AiBudgetExceededException {
        Long maxRequests = provider.getRequestsPerMonth();
        Long maxTokens = ownKey ? null : provider.getTokensPerMonth();
        Double maxCost = ownKey ? null : provider.getCostPerMonth();
        if (maxRequests == null && maxTokens == null && (maxCost == null || !provider.hasPrices())) {
            return;
        }
        String name = provider.getName() != null ? provider.getQualifiedName() : "";
        Totals t = monthTotals(name);
        String message = null;
        if (maxRequests != null && t.sent >= maxRequests) {
            message = Messages.AiUsage_RequestBudget(name, number(maxRequests), date(resetsOn()));
        } else if (maxTokens != null && t.tokens >= maxTokens) {
            message = Messages.AiUsage_TokenBudget(name, number(maxTokens), date(resetsOn()));
        } else if (maxCost != null
                && provider.hasPrices()
                && provider.estimateCost(t.inputTokens, t.outputTokens) >= maxCost) {
            message = Messages.AiUsage_CostBudget(name, money(maxCost), date(resetsOn()));
        }
        if (message != null) {
            LocalDate resets = resetsOn();
            throw new AiBudgetExceededException(
                    message, Duration.between(clock.instant(), resets.atStartOfDay(clock.getZone())), resets);
        }
    }

    /**
     * @return a short text saying the provider's monthly budget is reached and until when, or {@code null} if it is
     *     not
     */
    @CheckForNull
    String budgetReached(AiProvider provider) {
        try {
            checkBudget(provider);
            return null;
        } catch (AiBudgetExceededException e) {
            return e.isDaily()
                    ? Messages.AiUsage_DailyBudgetReached()
                    : Messages.AiUsage_BudgetReachedUntil(date(e.getResetsOn()));
        }
    }

    /** The first day of the next month. */
    LocalDate resetsOn() {
        return YearMonth.now(clock).plusMonths(1).atDay(1);
    }

    public static String date(LocalDate d) {
        return DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).format(d);
    }

    /** An amount in the unit the administrator set prices in, which has no currency here. */
    static String money(double amount) {
        return String.format("%,.2f", amount);
    }

    /** Large counts as people say them: 1.2M, 50K. */
    static String compact(long n) {
        if (n >= 1_000_000) {
            return new DecimalFormat("0.#").format(n / 1_000_000.0) + "M";
        }
        if (n >= 10_000) {
            return new DecimalFormat("0.#").format(n / 1_000.0) + "K";
        }
        return number(n);
    }

    public void serverLimits(String provider, @CheckForNull HttpHeaders headers) {
        if (headers == null) {
            return;
        }
        ServerLimits l = ServerLimits.from(headers, clock.instant());
        if (l != null) {
            serverLimits.put(provider, l);
        }
    }

    private static String purposeKey(@CheckForNull String purpose) {
        return purpose == null ? "" : purpose;
    }

    /**
     * Requests sent to a provider and the tokens they used in the current calendar month.
     *
     * @return {@code [requests, tokens]}
     */
    long[] thisMonth(String provider) {
        Totals t = monthTotals(provider);
        return new long[] {t.sent, t.tokens};
    }

    /** All records currently kept, oldest first. */
    public synchronized List<AiUsageRecord> records() {
        return List.copyOf(recent);
    }

    private synchronized Totals total(
            TreeMap<LocalDate, Map<String, Totals>> days, String key, LocalDate from, LocalDate to) {
        Totals sum = new Totals();
        for (Map<String, Totals> day : days.subMap(from, true, to, true).values()) {
            Totals t = day.get(key);
            if (t != null) {
                sum.add(t);
            }
        }
        return sum;
    }

    private Totals todayTotals(String provider) {
        LocalDate today = LocalDate.now(clock);
        return total(byProvider, provider, today, today);
    }

    /**
     * Requests sent to a provider and the tokens they used today.
     *
     * @return {@code [requests, tokens]}
     */
    long[] today(String provider) {
        Totals t = todayTotals(provider);
        return new long[] {t.sent, t.tokens};
    }

    public synchronized Totals monthTotals(String provider) {
        Totals sum = new Totals();
        Map<String, Totals> month = byMonth.get(YearMonth.now(clock).toString());
        if (month != null && month.get(provider) != null) {
            sum.add(month.get(provider));
        }
        return sum;
    }

    private synchronized Set<String> keys(TreeMap<LocalDate, Map<String, Totals>> days) {
        Set<String> keys = new LinkedHashSet<>();
        for (Map<String, Totals> day : days.values()) {
            keys.addAll(day.keySet());
        }
        return keys;
    }

    // ---- What the AI page shows. Every value is plain text; Jelly escapes it. ----

    /** A row of the usage tables: one provider or one purpose. */
    public static final class Row {
        private final String name;
        private final Totals today;
        private final Totals week;
        private Totals month;
        private String now = "";
        private String limits = "";
        private String server = "";
        private String budget = "";
        private String dayBudget = "";
        private String state = "";

        Row(String name, Totals today, Totals week) {
            this.name = name;
            this.today = today;
            this.week = week;
        }

        public String getName() {
            return name;
        }

        public String getTodayRequests() {
            return requests(today);
        }

        public String getTodayTokens() {
            return Messages.AiUsage_Tokens(today.tokens);
        }

        public String getWeekRequests() {
            return requests(week);
        }

        public String getWeekTokens() {
            return Messages.AiUsage_Tokens(week.tokens);
        }

        /** Requests this calendar month, or an empty string for a purpose row. */
        public String getMonthRequests() {
            return month == null ? "" : requests(month);
        }

        public String getMonthTokens() {
            return month == null ? "" : Messages.AiUsage_Tokens(month.tokens);
        }

        /** Running and waiting requests, and the concurrency limit. */
        public String getNow() {
            return now;
        }

        /** The quotas, with how much of them the last hour used. */
        public String getLimits() {
            return limits;
        }

        /** What the server's rate-limit headers said on the last answer. */
        public String getServer() {
            return server;
        }

        /** Today's use against the daily budgets, and the estimated spend; empty without daily budgets. */
        public String getDayBudget() {
            return dayBudget;
        }

        /** This month's use against the monthly budgets, and the estimated spend. */
        public String getBudget() {
            return budget;
        }

        /** Why the provider is not used: turned off, or a monthly budget reached; otherwise empty. */
        public String getState() {
            return state;
        }

        private static String requests(Totals t) {
            return t.notAnswered == 0
                    ? Messages.AiUsage_Requests(t.requests)
                    : Messages.AiUsage_RequestsNotAnswered(t.requests, t.notAnswered);
        }
    }

    /** A recent call, as text for the table. */
    public record Recent(
            String time,
            String provider,
            String model,
            String purpose,
            String user,
            String run,
            String outcome,
            String tokens,
            String duration) {}

    static String number(long n) {
        return String.format("%,d", n);
    }

    /** One row per provider on the AI page, then per provider a folder defines, then any other provider used. */
    public List<Row> getProviders() {
        LocalDate today = LocalDate.now(clock);
        LocalDate weekStart = today.minusDays(DAYS - 1);
        Map<String, AiProvider> configured = new LinkedHashMap<>();
        for (AiProvider p : AiProviderConfiguration.get().getProviders()) {
            configured.put(p.getName(), p);
        }
        if (AiFolders.available()) {
            for (AiProvider p : AiFolders.allFolderProviders()) {
                configured.put(p.getQualifiedName(), p);
            }
        }
        Set<String> names = new LinkedHashSet<>(configured.keySet());
        names.addAll(keys(byProvider));
        AiLimits limits = AiLimits.get();
        List<Row> rows = new ArrayList<>();
        for (String name : names) {
            Row row = new Row(name, total(byProvider, name, today, today), total(byProvider, name, weekStart, today));
            row.month = monthTotals(name);
            AiProvider p = configured.get(name);
            AiLimits.Gate gate = limits.existingGate(name);
            int max = p != null ? p.getEffectiveMaxConcurrentRequests() : gate != null ? gate.max : 0;
            if (max > 0) {
                row.now =
                        Messages.AiUsage_Now(gate != null ? gate.active() : 0, gate != null ? gate.waiting() : 0, max);
            }
            if (p != null) {
                List<String> quotas = new ArrayList<>();
                Integer maxRequests = p.getRequestsPerHour();
                Integer maxTokens = p.getTokensPerHour();
                if (maxRequests != null) {
                    quotas.add(
                            Messages.AiUsage_RequestQuota(number(limits.requestsInWindow(name)), number(maxRequests)));
                }
                if (maxTokens != null) {
                    quotas.add(Messages.AiUsage_TokenQuota(number(limits.tokensInWindow(name)), number(maxTokens)));
                }
                row.limits = quotas.isEmpty() ? Messages.AiUsage_NoQuota() : String.join(" · ", quotas);
                row.budget = budget(p, row.month);
                row.dayBudget = dayBudget(p, row.today);
                row.state = !p.isEnabled() ? Messages.AiUsage_Off() : Objects.requireNonNullElse(budgetReached(p), "");
            }
            ServerLimits s = serverLimits.get(name);
            if (s != null) {
                row.server = s.describe();
            }
            rows.add(row);
        }
        return rows;
    }

    private static String budget(AiProvider p, Totals month) {
        List<String> parts = new ArrayList<>();
        Long maxRequests = p.getRequestsPerMonth();
        Long maxTokens = p.getTokensPerMonth();
        Double maxCost = p.getCostPerMonth();
        if (maxRequests != null) {
            parts.add(Messages.AiUsage_RequestBudgetUsed(compact(month.sent), compact(maxRequests)));
        }
        if (maxTokens != null) {
            parts.add(Messages.AiUsage_TokenBudgetUsed(compact(month.tokens), compact(maxTokens)));
        }
        if (p.hasPrices()) {
            String spent = money(p.estimateCost(month.inputTokens, month.outputTokens));
            parts.add(
                    maxCost != null ? Messages.AiUsage_SpendOf(spent, money(maxCost)) : Messages.AiUsage_Spend(spent));
        }
        return String.join(" · ", parts);
    }

    private static String dayBudget(AiProvider p, Totals today) {
        Long maxRequests = p.getRequestsPerDay();
        Long maxTokens = p.getTokensPerDay();
        Double maxCost = p.getCostPerDay();
        List<String> parts = new ArrayList<>();
        if (maxRequests != null) {
            parts.add(Messages.AiUsage_RequestBudgetToday(compact(today.sent), compact(maxRequests)));
        }
        if (maxTokens != null) {
            parts.add(Messages.AiUsage_TokenBudgetToday(compact(today.tokens), compact(maxTokens)));
        }
        if (maxCost != null && p.hasPrices()) {
            parts.add(Messages.AiUsage_SpendOf(
                    money(p.estimateCost(today.inputTokens, today.outputTokens)), money(maxCost)));
        }
        return String.join(" · ", parts);
    }

    /** One row per purpose used in the last {@value #DAYS} days, busiest first. */
    public List<Row> getPurposes() {
        LocalDate today = LocalDate.now(clock);
        LocalDate weekStart = today.minusDays(DAYS - 1);
        List<Row> rows = new ArrayList<>();
        for (String key : keys(byPurpose)) {
            rows.add(new Row(
                    key.isEmpty() ? Messages.AiUsage_NoPurpose() : key,
                    total(byPurpose, key, today, today),
                    total(byPurpose, key, weekStart, today)));
        }
        rows.sort((a, b) -> Long.compare(b.week.requests, a.week.requests));
        return rows;
    }

    /** The latest calls, newest first. */
    public List<Recent> getRecent() {
        ArrayDeque<AiUsageRecord> all;
        synchronized (this) {
            all = new ArrayDeque<>(recent);
        }
        ZoneId zone = clock.getZone();
        LocalDate today = LocalDate.now(clock);
        DateTimeFormatter time = DateTimeFormatter.ofPattern("HH:mm:ss");
        DateTimeFormatter earlier = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT);
        List<Recent> out = new ArrayList<>();
        for (Iterator<AiUsageRecord> it = all.descendingIterator(); it.hasNext() && out.size() < SHOWN_RECENT; ) {
            AiUsageRecord r = it.next();
            var at = r.time().atZone(zone);
            out.add(new Recent(
                    at.toLocalDate().equals(today) ? time.format(at) : earlier.format(at),
                    r.provider(),
                    r.model() != null ? r.model() : "",
                    r.purpose() != null ? r.purpose() : "",
                    r.userId() != null ? r.userId() : "",
                    r.runId() != null ? r.runId() : "",
                    describe(r),
                    tokens(r.inputTokens(), r.outputTokens()),
                    Messages.AiUsage_Seconds(String.format("%.1f", r.duration().toMillis() / 1000.0))));
        }
        return out;
    }

    private static String tokens(@CheckForNull Integer in, @CheckForNull Integer out) {
        if (in == null && out == null) {
            return "";
        }
        return Messages.AiUsage_InOut(number(in != null ? in : 0), number(out != null ? out : 0));
    }

    /**
     * The outcome, saying how many secrets were masked, whether it used the request's own API key, and whether it was
     * a test that does not count.
     */
    public static String describe(AiUsageRecord r) {
        String s = outcome(r.outcome());
        if (r.masked() > 0) {
            s = Messages.AiUsage_OutcomeMasked(s, r.masked());
        }
        if (r.ownKey()) {
            s = Messages.AiUsage_OutcomeOwnKey(s);
        }
        return r.test() ? Messages.AiUsage_OutcomeTest(s) : s;
    }

    static String outcome(AiUsageRecord.Outcome o) {
        return switch (o) {
            case OK -> Messages.AiUsage_Outcome_OK();
            case ERROR -> Messages.AiUsage_Outcome_ERROR();
            case RATE_LIMITED -> Messages.AiUsage_Outcome_RATE_LIMITED();
            case BUSY -> Messages.AiUsage_Outcome_BUSY();
            case QUOTA -> Messages.AiUsage_Outcome_QUOTA();
            case BUDGET -> Messages.AiUsage_Outcome_BUDGET();
            case OFF -> Messages.AiUsage_Outcome_OFF();
            case BLOCKED -> Messages.AiUsage_Outcome_BLOCKED();
        };
    }
}
