package pl.firestar.antybot;

import com.google.inject.Inject;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.connection.PreLoginEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public class AntyBot {
    private final ProxyServer proxy;
    private final Logger log;
    private final Path dir;

    private final Properties cfg = new Properties();
    private final Map<String, Long> bans = new ConcurrentHashMap<>();
    private final Set<String> verified = ConcurrentHashMap.newKeySet();
    private final Map<String, Deque<Long>> joins = new HashMap<>();
    private final Map<String, Long> pending = new HashMap<>();
    private final Deque<Long> globalJoins = new ArrayDeque<>();
    private long attackUntil = 0;
    private long blocked = 0;
    private volatile boolean dirty = false;
    private Pattern nickPattern;

    private static final String DEFAULT_CONFIG = """
            # FirestarAntyBot - po zmianach wpisz: /antybot reload
            # Ile wejsc z jednego IP w oknie czasu = BAN
            wejscia-do-bana=3
            okno-sekundy=10
            ban-minuty=60
            # Max graczy online z jednego IP
            max-online-z-ip=2
            # Tryb ataku: tyle wejsc (wszystkie IP razem) w 10 sekund
            atak-prog=20
            atak-czas-sekundy=60
            # Dozwolone nicki
            nick-regex=^[a-zA-Z0-9_]{3,16}$
            # IP ktorych plugin nie rusza (po przecinku)
            biala-lista=127.0.0.1
            # Dodatkowa komenda z konsoli po banie, np: banip %ip% Boty  (puste = brak)
            komenda-konsoli=
            msg-ban=&c&lFIRESTAR &8| &7Twoje IP zostalo zablokowane (boty).
            msg-limit=&c&lFIRESTAR &8| &7Za duzo kont z Twojego IP.
            msg-nick=&c&lFIRESTAR &8| &7Niedozwolony nick.
            msg-atak=&c&lFIRESTAR &8| &7Weryfikacja: wejdz ponownie za &f5 sekund&7.
            """;

    @Inject
    public AntyBot(ProxyServer proxy, Logger log, @DataDirectory Path dir) {
        this.proxy = proxy;
        this.log = log;
        this.dir = dir;
    }

    @Subscribe
    public void onInit(ProxyInitializeEvent e) {
        load();
        proxy.getCommandManager().register(
                proxy.getCommandManager().metaBuilder("antybot").plugin(this).build(), new Cmd());
        proxy.getScheduler().buildTask(this, this::cleanup).repeat(5, TimeUnit.SECONDS).schedule();
        log.info("FirestarAntyBot wlaczony. Bany: {}", bans.size());
    }

    @Subscribe
    public void onShutdown(ProxyShutdownEvent e) {
        save();
    }

    @Subscribe(order = PostOrder.FIRST)
    public void onPreLogin(PreLoginEvent e) {
        String ip = ip(e.getConnection().getRemoteAddress());
        if (whitelisted(ip)) return;
        String deny = check(ip, e.getUsername());
        if (deny != null) {
            e.setResult(PreLoginEvent.PreLoginComponentResult.denied(text(deny)));
        }
    }

    /** Zwraca klucz wiadomosci odrzucenia albo null, gdy gracz moze wejsc. */
    private synchronized String check(String ip, String nick) {
        long now = System.currentTimeMillis();
        Long until = bans.get(ip);
        if (until != null) {
            if (until > now) { blocked++; return "msg-ban"; }
            bans.remove(ip);
            dirty = true;
        }

        Deque<Long> q = joins.computeIfAbsent(ip, k -> new ArrayDeque<>());
        trim(q, now - num("okno-sekundy", 10) * 1000L);
        q.addLast(now);
        if (q.size() >= num("wejscia-do-bana", 3)) {
            ban(ip, now);
            blocked++;
            return "msg-ban";
        }

        if (nick.matches("^(?=.*[0-9])[A-Z0-9]{10,16}$")) { blocked++; return "msg-nick"; }
        if (!nickPattern.matcher(nick).matches()) { blocked++; return "msg-nick"; }

        long online = proxy.getAllPlayers().stream()
                .filter(p -> ip(p.getRemoteAddress()).equals(ip)).count();
        if (online >= num("max-online-z-ip", 2)) { blocked++; return "msg-limit"; }

        int limit = num("atak-prog", 20);
        trim(globalJoins, now - 10_000L);
        if (globalJoins.size() < limit) globalJoins.addLast(now);
        if (globalJoins.size() >= limit) {
            if (attackUntil < now) log.warn("[AntyBot] WYKRYTO ATAK - tryb ataku wlaczony!");
            attackUntil = now + num("atak-czas-sekundy", 60) * 1000L;
        }

        // Tryb ataku: nowe IP musi wejsc drugi raz (po 4-30 s)
        if (attackUntil > now && !verified.contains(ip)) {
            String key = ip + "|" + nick;
            Long first = pending.get(key);
            if (first == null || now - first > 30_000L) {
                if (pending.size() < 10_000) pending.put(key, now);
                blocked++;
                return "msg-atak";
            }
            if (now - first < 4_000L) { blocked++; return "msg-atak"; }
            pending.remove(key);
        }
        return null;
    }

    private void ban(String ip, long now) {
        bans.put(ip, now + num("ban-minuty", 60) * 60_000L);
        verified.remove(ip);
        joins.remove(ip);
        dirty = true;
        log.warn("[AntyBot] ZBANOWANO IP {} na {} min (boty)", ip, num("ban-minuty", 60));
        proxy.getScheduler().buildTask(this, () -> {
            for (Player p : proxy.getAllPlayers()) {
                if (ip(p.getRemoteAddress()).equals(ip)) p.disconnect(text("msg-ban"));
            }
            String cmd = cfg.getProperty("komenda-konsoli", "").trim();
            if (!cmd.isEmpty()) {
                proxy.getCommandManager()
                        .executeAsync(proxy.getConsoleCommandSource(), cmd.replace("%ip%", ip));
            }
        }).schedule();
    }

    @Subscribe
    public void onPostLogin(PostLoginEvent e) {
        Player p = e.getPlayer();
        // IP jest zaufane dopiero po 60 s gry
        proxy.getScheduler().buildTask(this, () -> {
            if (p.isActive() && verified.add(ip(p.getRemoteAddress()))) dirty = true;
        }).delay(60, TimeUnit.SECONDS).schedule();
    }

    private void cleanup() {
        synchronized (this) {
            long now = System.currentTimeMillis();
            long from = now - num("okno-sekundy", 10) * 1000L;
            joins.values().removeIf(q -> { trim(q, from); return q.isEmpty(); });
            pending.values().removeIf(t -> now - t > 30_000L);
            if (bans.values().removeIf(t -> t < now)) dirty = true;
        }
        if (dirty) save();
    }

    private static void trim(Deque<Long> q, long from) {
        while (!q.isEmpty() && q.peekFirst() < from) q.pollFirst();
    }

    private static String ip(InetSocketAddress a) {
        return a.getAddress().getHostAddress();
    }

    private boolean whitelisted(String ip) {
        for (String s : cfg.getProperty("biala-lista", "").split(",")) {
            if (s.trim().equals(ip)) return true;
        }
        return false;
    }

    private int num(String key, int def) {
        try {
            return Math.max(1, Integer.parseInt(cfg.getProperty(key, "").trim()));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private Component text(String key) {
        return LegacyComponentSerializer.legacyAmpersand().deserialize(cfg.getProperty(key, "&cZablokowano."));
    }

    private synchronized void load() {
        try {
            Files.createDirectories(dir);
            Path c = dir.resolve("config.properties");
            if (!Files.exists(c)) Files.writeString(c, DEFAULT_CONFIG);
            cfg.clear();
            try (Reader r = Files.newBufferedReader(c, StandardCharsets.UTF_8)) { cfg.load(r); }

            Path b = dir.resolve("bany.properties");
            if (Files.exists(b)) {
                Properties p = new Properties();
                try (Reader r = Files.newBufferedReader(b)) { p.load(r); }
                p.stringPropertyNames().forEach(k -> bans.put(k, Long.parseLong(p.getProperty(k))));
            }
            Path v = dir.resolve("zaufane.txt");
            if (Files.exists(v)) verified.addAll(Files.readAllLines(v));
        } catch (IOException | NumberFormatException e) {
            log.error("Blad wczytywania plikow", e);
        }
        try {
            nickPattern = Pattern.compile(cfg.getProperty("nick-regex", "^[a-zA-Z0-9_]{3,16}$").trim());
        } catch (IllegalArgumentException e) {
            log.error("Zly nick-regex, uzywam domyslnego");
            nickPattern = Pattern.compile("^[a-zA-Z0-9_]{3,16}$");
        }
    }

    private synchronized void save() {
        try {
            Properties p = new Properties();
            bans.forEach((k, v) -> p.setProperty(k, Long.toString(v)));
            try (Writer w = Files.newBufferedWriter(dir.resolve("bany.properties"))) { p.store(w, "bany"); }
            Files.write(dir.resolve("zaufane.txt"), verified);
            dirty = false;
        } catch (IOException e) {
            log.error("Blad zapisu", e);
        }
    }

    private class Cmd implements SimpleCommand {
        @Override
        public void execute(Invocation inv) {
            String[] a = inv.arguments();
            String sub = a.length > 0 ? a[0].toLowerCase(Locale.ROOT) : "";
            switch (sub) {
                case "reload" -> { load(); say(inv, "Przeladowano."); }
                case "lista" -> say(inv, "Zbanowane IP: " + String.join(", ", bans.keySet()));
                case "unban" -> {
                    if (a.length < 2) { say(inv, "/antybot unban <ip>"); return; }
                    say(inv, bans.remove(a[1]) != null ? "Odbanowano " + a[1] : "Nie ma takiego bana.");
                    dirty = true;
                }
                case "status" -> say(inv, "Bany: " + bans.size() + " | zablokowane wejscia: " + blocked
                        + " | tryb ataku: " + (attackUntil > System.currentTimeMillis() ? "TAK" : "nie"));
                default -> say(inv, "/antybot <status|lista|unban|reload>");
            }
        }

        @Override
        public boolean hasPermission(Invocation inv) {
            return inv.source().hasPermission("antybot.admin");
        }

        private void say(Invocation inv, String msg) {
            inv.source().sendMessage(Component.text("[AntyBot] " + msg));
        }
    }
}
