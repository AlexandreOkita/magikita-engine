package rl.play;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import forge.ai.LobbyPlayerAi;
import forge.card.mana.ManaAtom;
import forge.deck.Deck;
import forge.deck.io.DeckSerializer;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.GameEntity;
import forge.game.GameRules;
import forge.game.GameState;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.mana.ManaPool;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.game.zone.Zone;
import forge.game.trigger.Trigger;
import forge.game.trigger.TriggerHandler;
import forge.game.trigger.WrappedAbility;
import forge.game.staticability.StaticAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.card.CardPlayOption;
import forge.item.PaperCard;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Replay saved bot decisions on stock Forge without the website.
 * File pos_*.txt = "# key=value" header lines + stock Forge's GameState text. Header: kind (PRIORITY / ATTACK), seat,
 * gameId + asked (the search seed inputs), the live option list (opt=), the live choice, value per option (val=), the
 * facts GameState drops that Forge has public setters for (x.*: commander tax, commander damage, spells cast this turn,
 * monarch, initiative), and a fingerprint of the game (fp.*) to measure what a reload loses.
 * Sidecar pos_*.assert: lines "must: TEXT" / "must_not: TEXT" (TEXT is matched, case-insensitive, inside the choice
 * string; "PASS" / "NO ATTACK" for doing nothing).
 *
 */
public final class PosLab {
    private PosLab() { }

    static final class Tap {
        final List<String> opts = new ArrayList<>();
        final List<String[]> vals = new ArrayList<>();     // {option, look-ahead value, final score}
        String src;
    }
    static final ThreadLocal<Tap> LAST = new ThreadLocal<>();

    static void tapPriority(Decision d, List<Double> s, Double[] sc, String src) {
        try {
            final Tap t = new Tap();
            t.src = src;
            for (int i = 0; i < d.opts.size(); i++) {
                final Decision.Opt o = d.opts.get(i);
                final String k = i == 0 ? "PASS" : o.ref instanceof SpellAbility ? canon((SpellAbility) o.ref) : String.valueOf(o.n);
                if (i > 0) { t.opts.add(k); }
                t.vals.add(new String[] { k, num(s != null && i < s.size() ? s.get(i) : null), num(sc != null && i < sc.length ? sc[i] : null) });
            }
            Collections.sort(t.opts);
            LAST.set(t);
        } catch (RuntimeException e) {
            System.out.println("POS tap error " + e);
        }
    }
    static String num(Double v) { return v == null || v.isNaN() ? "" : String.format(Locale.ROOT, "%.4f", v); }

    static String usage() {
        return "usage: PosLab replay DIR|FILE... [--out RESULT.jsonl] [--base BASE.jsonl] [--decks d0,d1,d2,d3] [--asserts]\n"
             + "  JVM switches (-Dkey=value) go before the class name; -Dpos.verbose=1 prints the fingerprint fields that differ.";
    }

    // The CLI runs from bridge or the Deckbench root. Also support a checkout under the training lab.
    private static final Path ROOT = (Files.isDirectory(Paths.get("services/forge-play")) ? Paths.get("") : Paths.get("../../.."))
            .toAbsolutePath().normalize();
    private static final Path LAB = ROOT.resolve("../..").normalize();
    static final String DECKS = System.getenv().getOrDefault("POSLAB_DECK_DIR",
            LAB.resolve("data/forge/decks/cmd_opponents").toString()) + "/";

    static void initializePlatform() {
        Path prepared = ROOT.resolve(".forge/interactive-forge/forge-gui");
        deckbench.bridge.HeadlessPlatform.initialize(System.getenv().getOrDefault("FORGE_ASSETS", prepared.toString()));
    }

    static final List<String> DEFAULT_DECKS = List.of(DECKS + "b2_alela-cunning-conqueror_archidekt-5607118.dck",
            DECKS + "b2_zurgo-stormrender_moxfield-jcohutvw9kgqucu2swalfg.dck", DECKS + "b3_korvold-fae-cursed-king_archidekt-7284452.dck",
            DECKS + "b3_sidisi-brood-tyrant_archidekt-171880.dck");

    public static void main(String[] a) throws Exception {
        if (a.length < 2) { System.out.println(usage()); return; }
        initializePlatform();
        final TabAgent agent = new TabAgent("mode=full");
        if (a[0].equals("replay")) {
            final List<Path> files = new ArrayList<>();
            Path out = null, base = null;
            List<String> decks = DEFAULT_DECKS;
            boolean asserts = false;
            for (int i = 1; i < a.length; i++) {
                switch (a[i]) {
                    case "--out" -> out = Paths.get(a[++i]);
                    case "--base" -> base = Paths.get(a[++i]);
                    case "--decks" -> decks = List.of(a[++i].split(","));
                    case "--asserts" -> asserts = true;
                    default -> {
                        final Path p = Paths.get(a[i]);
                        if (Files.isDirectory(p)) {
                            try (var s = Files.list(p)) { s.filter(PosLab::isPos).sorted().forEach(files::add); }
                        } else { files.add(p); }
                    }
                }
            }
            replay(agent, files, out, base, decks, asserts);
        } else { System.out.println(usage()); }
        System.exit(0);
    }
    static boolean isPos(Path p) { final String n = p.getFileName().toString(); return n.startsWith("pos_") && n.endsWith(".txt"); }

    // ------------------------------------------------------------------ match without the web layer
    static Match match(TabAgent agent, List<String> decks) {
        return match(agent, decks, true);
    }

    static Match match(TabAgent agent, List<String> decks, boolean replay) {
        final List<RegisteredPlayer> reg = new ArrayList<>();
        final Game[] holder = new Game[1];
        for (int i = 0; i < 4; i++) {
            final Deck d = DeckSerializer.fromFile(new File(decks.get(i)));
            final RegisteredPlayer rp = RegisteredPlayer.forCommander(d);
            rp.setTeamNumber(i % 2);
            final int seat = i;
            rp.setPlayer(new LobbyPlayerAi("Seat" + i, Set.of()) {
                boolean seated;
                @Override public Player createIngamePlayer(Game created, int id) {
                    final Player p = super.createIngamePlayer(created, id);
                    if (!seated) {
                        seated = true;
                        holder[0] = created;
                        p.dangerouslySetController(agent.controller(created, p, this, new LabTable(seat, holder, replay)));
                    }
                    return p;
                }
            });
            reg.add(rp);
        }
        final GameRules rules = new GameRules(GameType.Commander);
        rules.setAppliedVariants(EnumSet.of(GameType.Commander));
        rules.setWarnAboutAICards(false);
        return new Match(rules, reg, "PosLab");
    }

    static final class LabTable implements deckbench.bridge.BotAgent.Table {
        final int seat; final Game[] holder;
        final boolean replay;
        LabTable(int seat, Game[] holder, boolean replay) { this.seat = seat; this.holder = holder; this.replay = replay; }
        @Override public int seat() { return seat; }
        @Override public Player startingPlayer() { return holder[0].getRegisteredPlayers().get(0); }
        // The opening hand is discarded when loading a position. A mulligan here leaks a random
        // hand's mulligan count into the value model and consumes the replay's random sequence.
        @Override public boolean keepHand(java.util.function.BooleanSupplier ask) { return replay || ask.getAsBoolean(); }
        @Override public void casting(SpellAbility ability) { }
        @Override public <T> T unseen(java.util.function.Supplier<T> search) { return search.get(); }
    }

    /** runs the match on a thread named Game... (Forge's invoke() runs inline only on such a thread) and waits */
    static void run(Match m, Game g) throws InterruptedException {
        final Thread t = new Thread(() -> {
            try { m.startGame(g); } catch (Throwable e) { e.printStackTrace(System.out); }
        }, "Game-poslab");
        t.setDaemon(true);
        t.start();
        t.join();
    }

    // ------------------------------------------------------------------ keys, fingerprint, extras
    /** TabAgent's option key with the host card's id replaced by its name (ids differ after a reload) */
    static String canon(SpellAbility sa) {
        return ((sa.getHostCard() == null ? "-" : sa.getHostCard().getName()) + "|" + sa.getDescription() + "|" + sa.getPayCosts()).replace('\n', ' ').replace('\r', ' ');
    }
    static List<String> canon(List<SpellAbility> l) {
        final List<String> k = new ArrayList<>();
        for (SpellAbility sa : l) { k.add(canon(sa)); }
        Collections.sort(k);
        return k;
    }

    /** zone player seat ~ zone ~ name ~ ordinal among same-name cards of that zone (GameState keeps each zone's order) */
    static String key(Game g, Card c) {
        if (c == null) { return "-"; }
        final Zone z = c.getZone();
        if (z == null || z.getPlayer() == null) { return "?"; }
        final Player zp = z.getPlayer();
        int n = 0;
        for (Card o : zp.getCardsIn(z.getZoneType(), false)) { if (o == c) { break; } if (o.getName().equals(c.getName())) { n++; } }
        return idx(g, zp) + "~" + z.getZoneType() + "~" + c.getName() + "~" + n;
    }
    static Card find(Game g, String k) {
        final String[] v = k.split("~");
        if (v.length != 4) { return null; }
        final Player p = g.getPlayers().get(Integer.parseInt(v[0]));
        int n = Integer.parseInt(v[3]);
        for (Card o : p.getCardsIn(ZoneType.smartValueOf(v[1]), false)) { if (o.getName().equals(v[2]) && n-- == 0) { return o; } }
        return null;
    }
    static String ent(Game g, GameEntity e) {
        return e instanceof Player ? "p" + g.getPlayers().indexOf((Player) e) : e instanceof Card ? key(g, (Card) e) : "-";
    }
    static GameEntity unent(Game g, String r) {
        if (r.matches("p\\d+")) { return g.getPlayers().get(Integer.parseInt(r.substring(1))); }
        return find(g, r);
    }
    static String clean(String s) { return s == null ? "" : s.replace('\n', ' ').replace('\r', ' ').replace('|', '/'); }
    static String params(Map<String, String> m) {
        final List<String> l = new ArrayList<>();
        for (var e : m.entrySet()) { l.add(e.getKey() + "$ " + e.getValue()); }
        return String.join(" | ", l).replace('\n', ' ').replace('\r', ' ');
    }

    static String cardFp(Card c, boolean bf) {
        final StringBuilder sb = new StringBuilder(c.getName());
        if (bf) {
            if (c.isTapped()) { sb.append("/T"); }
            if (c.hasSickness() && c.isCreature()) { sb.append("/sick"); }
            if (c.getDamage() > 0) { sb.append("/dmg").append(c.getDamage()); }
            if (c.isFaceDown()) { sb.append("/fd"); }
            if (c.getEntityAttachedTo() != null) { sb.append("/on:").append(c.getEntityAttachedTo() instanceof Card ? ((Card) c.getEntityAttachedTo()).getName() : "player"); }
            if (c.getOwner() != c.getController()) { sb.append("/stolen"); }
            sb.append("/P").append(c.getNetPower()).append("T").append(c.getNetToughness());
        }
        if (!c.getCounters().isEmpty()) {
            final Map<String, Integer> m = new java.util.TreeMap<>();
            for (var e : c.getCounters().entrySet()) { m.put(e.getElement().toString(), e.getCount()); }
            sb.append("/c:").append(m);
        }
        if (c.isCommander()) { sb.append("/CMD"); }
        if (c.getExiledWith() != null) { sb.append("/exw:").append(c.getExiledWith().getName()); }
        return sb.toString();
    }

    static String idx(Game g, Player p) { return p == null ? "-" : String.valueOf(g.getPlayers().indexOf(p)); }

    /** facts per field name, to diff a recorded game against its reload */
    static Map<String, String> fp(Game g) {
        final Map<String, String> f = new LinkedHashMap<>();
        f.put("turn", g.getPhaseHandler().getTurn() + "/" + g.getPhaseHandler().getPhase() + "/active" + idx(g, g.getPhaseHandler().getPlayerTurn()));
        f.put("monarch", idx(g, g.getMonarch()));
        f.put("initiative", idx(g, g.getHasInitiative()));
        f.put("stack", String.valueOf(g.getStack().size()));
        int i = 0;
        for (Player p : g.getPlayers()) {
            final String q = "p" + i++ + ".";
            f.put(q + "life", String.valueOf(p.getLife()));
            f.put(q + "counters", String.valueOf(p.getCounters()));
            final ManaPool mp = p.getManaPool();
            final StringBuilder mana = new StringBuilder();
            for (byte c : ManaAtom.MANATYPES) { if (mp.getAmountOfColor(c) > 0) { mana.append(c).append('x').append(mp.getAmountOfColor(c)).append(' '); } }
            f.put(q + "manapool", mana.toString());
            f.put(q + "landsPlayed", String.valueOf(p.getLandsPlayedThisTurn()));
            f.put(q + "spellsCastThisTurn", String.valueOf(p.getSpellsCastThisTurn()));
            f.put(q + "drawnThisTurn", String.valueOf(p.getNumDrawnThisTurn()));
            final List<String> tax = new ArrayList<>();
            for (Card c : p.getCommanders()) { tax.add(c.getName() + "=" + p.getCommanderCast(c)); }
            f.put(q + "commanderCasts", tax.toString());
            final List<String> cd = new ArrayList<>();
            for (var e : p.getCommanderDamage()) { cd.add(e.getKey().getName() + "=" + e.getValue()); }
            Collections.sort(cd);
            f.put(q + "commanderDamage", cd.toString());
            for (ZoneType z : new ZoneType[] { ZoneType.Hand, ZoneType.Library, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command, ZoneType.Battlefield }) {
                final List<String> cs = new ArrayList<>();
                for (Card c : p.getCardsIn(z)) { cs.add(cardFp(c, z == ZoneType.Battlefield)); }
                if (z != ZoneType.Library && z != ZoneType.Graveyard) { Collections.sort(cs); }
                f.put(q + z, String.join(";", cs));
            }
        }
        return f;
    }

    // GameState drops the count and Player has only a resetter. Replaying draws would fire triggers and
    // change the hand and library. The old capture format records total draws, not extra draws.
    static void restoreDrawCounts(Game game, Map<String, String> saved) {
        try {
            final var count = Player.class.getDeclaredField("numDrawnThisTurn");
            count.setAccessible(true);
            int i = 0;
            for (Player player : game.getPlayers()) {
                final String value = saved.get("p" + i++ + ".drawnThisTurn");
                if (value == null) { continue; }
                final int n = Integer.parseInt(value);
                count.setInt(player, n);
                player.getView().set(forge.trackable.TrackableProperty.NumDrawnThisTurn, n);
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot restore the saved Forge draw count", e);
        }
    }

    /** [POS2 11-27] what GameState cannot carry in a 4-seat game: seats alive, combat, may-play effects, emblems, the stack */
    static void extras2(Game g, StringBuilder sb) {
        final List<String> alive = new ArrayList<>();
        for (Player p : g.getPlayers()) { alive.add(String.valueOf(g.getRegisteredPlayers().indexOf(p))); }
        sb.append("# alive=").append(String.join(",", alive)).append('\n');
        sb.append("# phase=").append(g.getPhaseHandler().getPhase()).append('\n');
        sb.append("# stack=").append(g.getStack().size()).append('\n');
        final Combat cb = g.getCombat();
        if (cb != null) {
            for (Card a : cb.getAttackers()) {
                sb.append("# x.atk=").append(key(g, a)).append('|').append(ent(g, cb.getDefenderByAttacker(a)));
                // A blocked attacker stays blocked even if its last blocker left combat.
                if (cb.isBlocked(a) && cb.getBlockers(a).isEmpty()) { sb.append("|blocked"); }
                sb.append('\n');
            }
            for (Card b : cb.getAllBlockers()) {
                for (Card a : cb.getAttackersBlockedBy(b)) { sb.append("# x.blk=").append(key(g, b)).append('|').append(key(g, a)).append('\n'); }
            }
            if (g.getPhaseHandler().is(PhaseType.COMBAT_FIRST_STRIKE_DAMAGE)) {
                final var dealt = CombatSnap.firstStrikers(cb);
                if (dealt != null) {
                    for (Card c : dealt) {
                        if (cb.isAttacking(c) || cb.isBlocking(c)) { sb.append("# x.struck=").append(key(g, c)).append('\n'); }
                    }
                }
            }
        }
        for (Player p : g.getPlayers()) {
            for (Card c : p.getCardsIn(ZoneType.Exile)) {      // "you may cast it" from an effect (Prepared Spell, impulse draw ...)
                for (var e : c.getMayPlay().entrySet()) {
                    final Card host = e.getKey().getHostCard();
                    if (host != null && host.isInPlay()) { continue; }      // a permanent's static: reloads with the permanent
                    for (Player q : e.getValue().getPlayers()) {
                        sb.append("# x.mayplay=").append(key(g, c)).append('|').append(idx(g, q)).append('|')
                          .append(e.getValue().getPayManaCost() == CardPlayOption.PayManaCost.NO ? "free" : "pay").append('\n');
                    }
                }
            }
            for (Card c : p.getCardsIn(ZoneType.Command)) {
                if (!c.isEmblem()) { continue; }
                final String q = idx(g, p) + "|" + clean(c.getName()) + "|";
                for (StaticAbility st : c.getStaticAbilities()) { sb.append("# x.emst=").append(q).append(params(st.getMapParams())).append('\n'); }
                for (Trigger t : c.getTriggers()) { sb.append("# x.emtr=").append(q).append(params(t.getMapParams())).append('\n'); }
                for (var e : c.getSVars().entrySet()) { sb.append("# x.emsv=").append(q).append(e.getKey()).append('|').append(clean(e.getValue())).append('\n'); }
            }
        }
        final List<String> stk = new ArrayList<>();      // the iterator runs top first: lines are written bottom first
        for (SpellAbilityStackInstance si : g.getStack()) {
            final SpellAbility sa = si.getSpellAbility();
            final Card host = sa.getHostCard();
            final String kind, ref;
            if (sa instanceof WrappedAbility) {
                final Trigger t = ((WrappedAbility) sa).getTrigger();
                final Card th = t == null ? null : t.getHostCard();
                kind = "T";
                ref = key(g, th) + "|" + (th == null ? -1 : th.getTriggers().indexOf(t));
            } else if (sa.isSpell()) {
                kind = "S";
                ref = clean(host == null ? "-" : host.getName()) + "|" + (host == null ? -1 : host.getSpells().indexOf(sa.getRootAbility()));
            } else {
                kind = "A";
                int i = -1;
                if (host != null) {
                    final String d = sa.getRootAbility().getDescription();
                    for (int j = 0; j < host.getSpellAbilities().size(); j++) { if (host.getSpellAbilities().get(j).getDescription().equals(d)) { i = j; break; } }
                }
                ref = key(g, host) + "|" + i;
            }
            final List<String> tg = new ArrayList<>();
            int d = 0;
            for (SpellAbility s = sa instanceof WrappedAbility ? ((WrappedAbility) sa).getWrappedAbility() : sa; s != null; s = s.getSubAbility(), d++) {
                if (s.getTargets() == null) { continue; }
                for (GameEntity e : s.getTargets().getTargetEntities()) { tg.add(d + ":" + ent(g, e)); }
                for (SpellAbility ts : s.getTargets().getTargetSpells()) {
                    int index = g.getStack().size(), slot = -1;
                    for (SpellAbilityStackInstance item : g.getStack()) {
                        index--;
                        if (item.getSpellAbility().getId() == ts.getId()) { slot = index; break; }
                    }
                    tg.add(d + ":stack@" + slot);
                }
            }
            stk.add(0, "# x.stk=" + idx(g, sa.getActivatingPlayer()) + "|" + kind + "|" + ref + "|" + String.join(";", tg) + "|" + clean(si.getStackDescription())
                    + (sa.getXManaCostPaid() == null ? "" : "|" + sa.getXManaCostPaid()) + "\n");
        }
        for (String l : stk) { sb.append(l); }
    }

    /** [POS2 11-27] after GameState + the simple extras: dead seats are handled before; here combat, effects, stack */
    static String restoreLate(Game g, List<String> xs, PhaseType realPhase) {
        return restoreLate(g, xs, realPhase, false);
    }

    static String restoreLate(Game g, List<String> xs, PhaseType realPhase, boolean markUnblocked) {
        final List<String> bad = new ArrayList<>();
        final Player active = g.getPhaseHandler().getPlayerTurn();
        if (realPhase != null) { g.getPhaseHandler().devModeSet(realPhase, active, false, g.getPhaseHandler().getTurn()); }
        repairTokens(g, bad);
        Combat cb = null;
        final Map<String, Card> emblems = new LinkedHashMap<>();
        final List<String> stk = new ArrayList<>();
        for (String l : xs) {
            final int e = l.indexOf('=');
            final String k = l.substring(0, e), val = l.substring(e + 1);
            try {
                switch (k) {
                    // GameState omits temporary continuous effects. Explicit snapshots only,
                    // never infer them from an expected choice or a printed power/toughness.
                    case "untilEOT" -> {
                        final String[] v = val.split("\\|", -1); // ref | +P | +T | added types | keywords
                        final Card c = find(g, v[0]);
                        if (c == null || v.length != 5) { bad.add(l); break; }
                        final int power = Integer.parseInt(v[1]), toughness = Integer.parseInt(v[2]);
                        final long ts = g.getNextTimestamp();
                        if (!v[3].isEmpty()) {
                            c.addChangedCardTypes(new forge.card.CardType(List.of(v[3].split(";")), true),
                                    null, false, Set.of(), ts, 0, true, false);
                        }
                        if (!v[4].isEmpty()) {
                            c.addChangedCardKeywords(List.of(v[4].split(";")), List.of(), false, ts, null);
                        }
                        c.addPTBoost(power, toughness, ts, 0);
                        g.getEndOfTurn().addUntil(() -> {
                            c.removePTBoost(ts, 0);
                            if (!v[3].isEmpty()) { c.removeChangedCardTypes(ts, 0); }
                            if (!v[4].isEmpty()) { c.removeChangedCardKeywords(ts, 0); }
                        });
                        g.getAction().checkStaticAbilities();
                    }
                    case "atk" -> {
                        final String[] v = val.split("\\|");
                        if (cb == null) { cb = new Combat(active); g.getPhaseHandler().setCombat(cb); }
                        final Card a = find(g, v[0]);
                        final GameEntity d = unent(g, v[1]);
                        if (a == null || d == null) { bad.add(l); } else {
                            cb.addAttacker(a, d);
                            if (v.length > 2 && "blocked".equals(v[2])) { cb.setBlocked(a, true); }
                        }
                    }
                    case "struck" -> {
                        final Card c = find(g, val);
                        final var dealt = cb == null ? null : CombatSnap.firstStrikers(cb);
                        if (dealt == null || c == null) { bad.add(l); } else { dealt.add(c); }
                    }
                    case "blk" -> {
                        final String[] v = val.split("\\|");
                        final Card b = find(g, v[0]), a = find(g, v[1]);
                        if (cb == null || a == null || b == null) { bad.add(l); } else { cb.addBlocker(a, b); }
                    }
                    case "mayplay" -> {
                        final String[] v = val.split("\\|");
                        Card c = find(g, v[0]);
                        final Player q = g.getPlayers().get(Integer.parseInt(v[1]));
                        if (c == null) {      // a copy made in exile (Prepared Spell ...) loads as a token and dies to state-based actions
                            final String[] kk = v[0].split("~");
                            final PaperCard pc = forge.StaticData.instance().getCommonCards().getCard(kk[2]);
                            if (pc != null) {
                                final Player zp = g.getPlayers().get(Integer.parseInt(kk[0]));
                                c = g.getAction().moveTo(ZoneType.Exile, forge.game.card.CardFactory.getCard(pc, zp, g), null, null);
                            }
                        }
                        if (c == null) { bad.add(l); break; }
                        final SpellAbility eff = forge.game.ability.AbilityFactory.getAbility("DB$ Effect | RememberObjects$ Self | StaticAbilities$ PosPlay | ForgetOnMoved$ Exile | Duration$ Permanent", c);
                        eff.setSVar("PosPlay", "Mode$ Continuous | MayPlay$ True | EffectZone$ Command | Affected$ Card.IsRemembered | AffectedZone$ Exile"
                                + ("free".equals(v[2]) ? " | MayPlayWithoutManaCost$ True" : "") + " | Description$ You may cast the card (restored).");
                        eff.setActivatingPlayer(q);
                        eff.resolve();
                    }
                    case "emst", "emtr", "emsv" -> {
                        final String[] v = val.split("\\|", 3);
                        final Player p = g.getPlayers().get(Integer.parseInt(v[0]));
                        Card em = emblems.get(v[0] + "|" + v[1]);
                        if (em == null) {
                            Card host = null;
                            for (Card c : p.getCardsIn(ZoneType.Command)) { host = c; break; }
                            if (host == null) { for (Card c : g.getCardsInGame()) { host = c; break; } }
                            em = forge.game.ability.SpellAbilityEffect.createEffect(null, host, p, v[1].startsWith("Emblem") ? v[1] : "Emblem - " + v[1], null, g.getNextTimestamp());
                            emblems.put(v[0] + "|" + v[1], em);
                        }
                        if (k.equals("emst")) { em.addStaticAbility(v[2]); }
                        else if (k.equals("emtr")) { em.addTrigger(TriggerHandler.parseTrigger(v[2], em, true)); }
                        else { final int b = v[2].indexOf('|'); em.setSVar(v[2].substring(0, b), v[2].substring(b + 1)); }
                    }
                    case "stk" -> stk.add(val);
                    default -> { }
                }
            } catch (RuntimeException ex) {
                bad.add(l + " (" + ex + ")");
            }
        }
        for (Card em : emblems.values()) {
            try { g.getAction().moveToCommand(em, null); } catch (RuntimeException ex) { bad.add("emblem " + em.getName() + " (" + ex + ")"); }
        }
        if (cb != null) {
            if (markUnblocked) {
                for (Card a : cb.getAttackers()) {
                    // addBlocker records pairs only. Rebuild both states without firing triggers again.
                    cb.setBlocked(a, cb.isBlocked(a) || !cb.getBlockers(a).isEmpty());
                }
            }
            g.updateCombatForView();
        }
        final List<SpellAbility> restored = new ArrayList<>();
        for (String val : stk) {
            boolean ok = false;
            try {
                ok = restoreStack(g, val, restored);
                if (!ok) { bad.add("stk=" + val); }
            }
            catch (RuntimeException ex) { bad.add("stk=" + val + " (" + ex + ")"); }
            restored.add(ok ? g.getStack().peekAbility() : null);
        }
        try { g.getAction().checkStateEffects(true); } catch (RuntimeException ex) { bad.add("checkStateEffects (" + ex + ")"); }
        for (String b : bad) { System.out.println("POS not restored: " + b); }
        return bad.isEmpty() ? "" : bad.size() + " not restored";
    }

    /**
     * GameState rebuilds a token from name / P/T / types / keywords only: a Treasure loses its mana ability, a Clue its draw.
     * The token script named by the image key (or a card of the same name, for token copies) gives back the missing
     * abilities, triggers, statics and SVars.
     */
    static void repairTokens(Game g, List<String> bad) {
        for (Player p : g.getPlayers()) {
            for (Card c : p.getCardsIn(ZoneType.Battlefield, false)) {
                if (!c.isToken()) { continue; }
                try {
                    String ik = c.getImageKey();
                    if (ik != null && ik.startsWith("t:")) { ik = ik.substring(2); }
                    final String script = ik == null ? null : ik.split("[|]")[0];
                    forge.item.IPaperCard pc = script == null || script.isEmpty() || script.equals("null") ? null : forge.StaticData.instance().getAllTokens().getToken(script);
                    if (pc == null) { pc = forge.StaticData.instance().getCommonCards().getCard(c.getName()); }
                    if (pc == null) { continue; }
                    final Card proto = forge.game.card.CardFactory.getCard(pc, p, g);
                    final Set<String> have = new java.util.HashSet<>();
                    for (SpellAbility sa : c.getSpellAbilities()) { have.add(sa.getDescription()); }
                    for (SpellAbility sa : proto.getSpellAbilities()) { if (have.add(sa.getDescription())) { c.addSpellAbility(sa.copy(c, false)); } }
                    if (c.getTriggers().isEmpty()) { for (Trigger t : proto.getTriggers()) { c.addTrigger(t.copy(c, false)); } }
                    if (c.getStaticAbilities().isEmpty()) { for (StaticAbility st : proto.getStaticAbilities()) { c.addStaticAbility(st.copy(c, false, false)); } }
                    for (var e : proto.getSVars().entrySet()) { if (!c.hasSVar(e.getKey())) { c.setSVar(e.getKey(), e.getValue()); } }
                } catch (RuntimeException ex) {
                    bad.add("token " + c.getName() + " (" + ex + ")");
                }
            }
        }
    }

    /** puts one saved stack item back: a spell (a new copy of the card, same targets), an activated or a triggered ability of the same host */
    static boolean restoreStack(Game g, String val) {
        final List<SpellAbility> items = new ArrayList<>();
        for (SpellAbilityStackInstance item : g.getStack()) { items.add(0, item.getSpellAbility()); }
        return restoreStack(g, val, items);
    }

    private static boolean restoreStack(Game g, String val, List<SpellAbility> items) {
        final String[] v = val.split("\\|", -1);      // ctrl | kind | ref | idx | targets | description [| X]
        final Player ctrl = g.getPlayers().get(Integer.parseInt(v[0]));
        SpellAbility sa;
        final int i = Integer.parseInt(v[3]);
        switch (v[1]) {
            case "S" -> {
                final PaperCard pc = forge.StaticData.instance().getCommonCards().getCard(v[2]);
                if (pc == null) { return false; }
                final Card c = Card.fromPaperCard(pc, ctrl);
                final List<SpellAbility> sp = new ArrayList<>(c.getSpells());
                if (sp.isEmpty()) { return false; }
                sa = sp.get(i >= 0 && i < sp.size() ? i : 0);
            }
            case "A" -> {
                final Card h = find(g, v[2]);
                if (h == null || i < 0 || i >= h.getSpellAbilities().size()) { return false; }
                sa = h.getSpellAbilities().get(i).copy(h, false);
            }
            case "T" -> {
                final Card h = find(g, v[2]);
                if (h == null || i < 0 || i >= h.getTriggers().size()) { return false; }
                final Trigger t = h.getTriggers().get(i);
                final SpellAbility ab = t.ensureAbility();
                if (ab == null) { return false; }
                final SpellAbility copy = ab.copy(h, false);
                copy.setActivatingPlayer(ctrl);
                copy.setTrigger(t);
                sa = new WrappedAbility(t, copy, ctrl);
            }
            default -> { return false; }
        }
        sa.setActivatingPlayer(ctrl);
        if (v.length > 6 && !v[6].isEmpty()) { sa.setXManaCostPaid(Integer.valueOf(v[6])); }
        if (!v[4].isEmpty()) {
            for (String tg : v[4].split(";")) {
                final int c = tg.indexOf(':');
                final int depth = Integer.parseInt(tg.substring(0, c));
                final String r = tg.substring(c + 1);
                SpellAbility s = sa instanceof WrappedAbility ? ((WrappedAbility) sa).getWrappedAbility() : sa;
                for (int d = 0; d < depth && s != null; d++) { s = s.getSubAbility(); }
                if (s == null || r.equals("stack")) { return false; }
                if (r.startsWith("stack@")) {
                    int slot = Integer.parseInt(r.substring(6));
                    if (slot < 0 || slot >= items.size() || items.get(slot) == null) { return false; }
                    s.getTargets().add(items.get(slot));
                    continue;
                }
                final GameEntity e = unent(g, r);
                if (e == null) { return false; }
                s.getTargets().add(e);
            }
        }
        g.getTriggerHandler().setSuppressAllTriggers(true);
        try { g.getStack().addAndUnfreeze(sa); } finally { g.getTriggerHandler().setSuppressAllTriggers(false); }
        return true;
    }

    /**
     * [FEAT5 11-27] Face-down cards. GameState writes "|FaceDown" (morph, disguise) and "|FaceDown:Manifested" / ":Cloaked"; on
     * load it gives a manifested / cloaked card an EmptySa without a card state, and the move to the battlefield throws a
     * NullPointerException in Card.getFacedownImageKey (stock Forge 2.0.16: every position with a manifested card gave no
     * answer). The suffix is removed before GameState parses the text (the card loads face down) and put back afterwards with
     * Card.setManifested / setCloaked and an EmptySa that has the card's original state. Returns {player, card name, M|C}.
     */
    static List<String[]> stripFaceDown(List<String> body) {
        final List<String[]> out = new ArrayList<>();
        if ("0".equals(System.getProperty("pos.facedown"))) { return out; }
        for (int i = 0; i < body.size(); i++) {
            final String l = body.get(i);
            final java.util.regex.Matcher m = java.util.regex.Pattern.compile("^p(\\d+)battlefield=(.*)$").matcher(l);
            if (!m.matches() || !(l.contains("FaceDown:Manifested") || l.contains("FaceDown:Cloaked"))) { continue; }
            final String[] cards = m.group(2).split(";", -1);
            for (int j = 0; j < cards.length; j++) {
                for (String suf : new String[] { ":Manifested", ":Cloaked" }) {
                    if (!cards[j].contains("|FaceDown" + suf)) { continue; }
                    out.add(new String[] { m.group(1), cards[j].split("\\|")[0], suf.equals(":Manifested") ? "M" : "C" });
                    cards[j] = cards[j].replace("|FaceDown" + suf, "|FaceDown");
                }
            }
            body.set(i, "p" + m.group(1) + "battlefield=" + String.join(";", cards));
        }
        return out;
    }
    static void restoreFaceDown(Game g, List<String[]> fd) {
        for (String[] f : fd) {
            Card hit = null;
            for (Card c : g.getPlayers().get(Integer.parseInt(f[0])).getCardsIn(ZoneType.Battlefield, false)) {
                if (!c.isFaceDown() || c.isManifested() || c.isCloaked()) { continue; }
                final forge.game.card.CardState o = c.getState(forge.card.CardStateName.Original);
                if (o != null && o.getName().equals(f[1])) { hit = c; break; }
            }
            if (hit == null) { System.out.println("POS not restored: face-down " + String.join("|", f)); continue; }
            final SpellAbility sa = new SpellAbility.EmptySa(f[2].equals("M") ? forge.game.ability.ApiType.Manifest : forge.game.ability.ApiType.Cloak, hit);
            sa.setCardState(hit.getState(forge.card.CardStateName.Original));
            if (f[2].equals("M")) { hit.setManifested(sa); } else { hit.setCloaked(sa); }
        }
    }

    static Card commander(Player owner, String name) {
        for (Card c : owner.getCommanders()) { if (c.getName().equals(name)) { return c; } }
        return null;
    }

    static void applyExtras(Game g, List<String> xs) {
        for (String l : xs) {
            try {
                final int e = l.indexOf('=');
                final String k = l.substring(0, e);
                final String[] v = l.substring(e + 1).split("\\|");
                final List<Player> ps = g.getPlayers();
                switch (k) {
                    case "mulls" -> {
                        if (ps.get(Integer.parseInt(v[0])).getController() instanceof RlController ctl) {
                            ctl.mulls = Integer.parseInt(v[1]);
                        }
                    }
                    case "cmdcast" -> {
                        final Player p = ps.get(Integer.parseInt(v[0]));
                        final Card c = commander(p, v[1]);
                        for (int i = Integer.parseInt(v[2]); c != null && i > 0; i--) { p.incCommanderCast(c); }
                    }
                    case "cmddmg" -> {
                        Card c = Integer.parseInt(v[1]) < 0 ? null : commander(ps.get(Integer.parseInt(v[1])), v[2]);
                        // [FEAT5] -1 = the commander's owner has left the game: look it up among the registered players
                        for (int r = 0; c == null && r < g.getRegisteredPlayers().size(); r++) { c = commander(g.getRegisteredPlayers().get(r), v[2]); }
                        if (c != null) { ps.get(Integer.parseInt(v[0])).addCommanderDamage(c, Integer.parseInt(v[3])); }
                    }
                    case "cast" -> {      // the stack's this-turn list holds the spells themselves: one of that card's spells stands in
                        final Player p = ps.get(Integer.parseInt(v[0]));
                        Card host = null;
                        for (Card c : g.getCardsInGame()) { if (c.getName().equals(v[1]) && c.getOwner() == p) { host = c; break; } }
                        if (host == null) { for (Card c : g.getCardsInGame()) { if (c.getName().equals(v[1])) { host = c; break; } } }
                        final SpellAbility sa = host == null ? null : host.getFirstSpellAbility();
                        if (sa == null) { System.out.println("POS extra not applied (no spell): " + l); break; }
                        final SpellAbility copy = sa.copy(host, true);
                        copy.setActivatingPlayer(p);
                        g.getStack().getSpellsCastThisTurn().add(copy);
                    }
                    case "spells" -> { }      // first files of step 2: replaced by cast
                    case "atk", "blk", "struck", "mayplay", "emst", "emtr", "emsv", "stk" -> { }      // [POS2] restoreLate
                    case "monarch" -> { final Player p = ps.get(Integer.parseInt(v[0])); p.createMonarchEffect(null); g.setMonarch(p); }
                    case "initiative" -> { final Player p = ps.get(Integer.parseInt(v[0])); g.setHasInitiative(p); p.createInitiativeEffect(null); }
                    default -> System.out.println("POS unknown extra " + l);
                }
            } catch (RuntimeException ex) {
                System.out.println("POS extra not applied: " + l + " (" + ex + ")");
            }
        }
    }

    /** the attack as a sorted readable list: attacker -> player seat / planeswalker */
    static String attackOf(Game g, Combat c) {
        if (c == null || c.getAttackers().isEmpty()) { return "NO ATTACK"; }
        final List<String> l = new ArrayList<>();
        for (Card a : c.getAttackers()) {
            final GameEntity d = c.getDefenderByAttacker(a);
            l.add(a.getName() + "->" + (d instanceof Player ? "p" + g.getPlayers().indexOf((Player) d) : d instanceof Card ? ((Card) d).getName() : "?"));
        }
        Collections.sort(l);
        return String.join(", ", l);
    }
    static List<String> attackers(Player me) {
        final List<String> l = new ArrayList<>();
        for (Card c : forge.game.combat.CombatUtil.getPossibleAttackers(me)) { l.add(c.getName()); }
        Collections.sort(l);
        return l;
    }

    /**
     * [FEAT5 11-27] kind=CMDZONE: the commander-zone replacement choice asked again. Header cz.card (the commander, owned by
     * the position's seat) and cz.orig (the zone it would stay in: Graveyard / Exile / Library ...). If the commander is not
     * there in the saved state (saved before the move), it is put there silently (zone lists, no zone-change event), then the
     * bot's own scorer (Tab.chooseReplacement through OurAi.REPL_SCORER) answers: COMMAND (yes) or STAY (no).
     */
    static String replayCmdZone(Game g, Player me, Pos pos, List<String> newOpts) {
        final Card cmd = commander(me, pos.h.getOrDefault("cz.card", ""));
        if (cmd == null || OurAi.REPL_SCORER == null) { System.out.println("POS CMDZONE: no commander " + pos.h.get("cz.card") + " for seat " + pos.h.get("seat")); return null; }
        final ZoneType orig = ZoneType.smartValueOf(pos.h.getOrDefault("cz.orig", "Graveyard"));
        final Zone z = g.getZoneOf(cmd);
        if (z == null || !z.is(orig)) {
            if (z != null) { final List<Card> l = new ArrayList<>(z.getCards()); l.remove(cmd); z.setCards(l); }
            final forge.game.zone.PlayerZone zo = cmd.getOwner().getZone(orig);
            final List<Card> l2 = new ArrayList<>(zo.getCards());
            l2.add(cmd);
            zo.setCards(l2);
            cmd.setZone(zo);
        }
        newOpts.add("COMMAND"); newOpts.add("STAY");
        final Boolean ans = OurAi.REPL_SCORER.choose(g, cmd.getOwner(), null, null, cmd);
        return ans == null ? null : ans ? "COMMAND" : "STAY";
    }

    /** the defender's creatures that can block some attacker (sorted names) */
    static List<String> blockers(Player defender, Combat combat) {
        final List<String> l = new ArrayList<>();
        boolean attacked = false;
        for (Card a : combat.getAttackers()) {
            final GameEntity d = combat.getDefenderByAttacker(a);
            if (d == defender || (d instanceof Card && ((Card) d).getController() == defender)) { attacked = true; break; }
        }
        if (!attacked) { return l; }
        for (Card b : defender.getCreaturesInPlay()) { if (forge.game.combat.CombatUtil.canBlock(b, combat)) { l.add(b.getName()); } }
        Collections.sort(l);
        return l;
    }
    /** the block as a sorted readable list: blocker -> attacker, or NO BLOCK */
    static String blockOf(Game g, Combat c, Player defender) {
        final List<String> l = new ArrayList<>();
        for (Card b : c.getAllBlockers()) {
            if (b.getController() != defender) { continue; }
            for (Card a : c.getAttackersBlockedBy(b)) { l.add(b.getName() + "->" + a.getName()); }
        }
        if (l.isEmpty()) { return "NO BLOCK"; }
        Collections.sort(l);
        return String.join(", ", l);
    }

    // ------------------------------------------------------------------ replay
    static final class Pos {
        final Map<String, String> h = new LinkedHashMap<>();
        final List<String> opts = new ArrayList<>(), xs = new ArrayList<>(), body = new ArrayList<>();
        final Map<String, String> fp = new LinkedHashMap<>();
        Pos(List<String> lines) {
            boolean state = false;
            for (String l : lines) {
                if (state) { if (!l.isBlank() && !l.startsWith("#")) { body.add(l); } continue; }
                if (l.equals("#STATE")) { state = true; }
                else if (l.startsWith("# opt=")) { opts.add(l.substring(6)); }
                else if (l.startsWith("# x.")) { xs.add(l.substring(4)); }
                else if (l.startsWith("# fp.")) { final int e = l.indexOf('='); fp.put(l.substring(5, e), l.substring(e + 1)); }
                else if (l.startsWith("# val=")) { /* the live values: kept in the file only */ }
                else if (l.startsWith("# ")) { final int e = l.indexOf('='); if (e > 0) { h.put(l.substring(2, e), l.substring(e + 1)); } }
                else if (!l.isBlank() && !l.startsWith("#")) { body.add(l); state = true; }      // step-1 files: no #STATE marker
            }
        }
        String kind() { return h.getOrDefault("kind", "PRIORITY"); }
    }

    static void replay(TabAgent agent, List<Path> files, Path out, Path base, List<String> decks, boolean onlyAsserts) throws Exception {
        TabAgent.SCORE_HOOK = PosLab::tapPriority;
        final Map<String, String> baseChoice = new LinkedHashMap<>();
        if (base != null) {
            for (String l : Files.readAllLines(base, StandardCharsets.UTF_8)) {
                if (l.isBlank()) { continue; }
                final JsonObject o = JsonParser.parseString(l).getAsJsonObject();
                if (o.has("choice") && !o.get("choice").isJsonNull()) { baseChoice.put(o.get("id").getAsString(), o.get("choice").getAsString()); }
            }
        }
        final Gson gson = new Gson();
        final StringBuilder res = new StringBuilder();
        int done = 0, sameOpts = 0, sameLive = 0, changed = 0, compared = 0, aPass = 0, aFail = 0;
        long totalMs = 0, decideMs = 0;
        final Map<String, Integer> lostFields = new java.util.TreeMap<>();
        final List<String> changes = new ArrayList<>();
        final Map<String, int[]> byGroup = new java.util.TreeMap<>();
        for (Path f : files) {
            final String id = f.getFileName().toString().replaceFirst("\\.txt$", "");
            final Path af = f.resolveSibling(id + ".assert");
            final List<String> asserts = Files.exists(af) ? Files.readAllLines(af, StandardCharsets.UTF_8) : List.of();
            if (onlyAsserts && asserts.isEmpty()) { continue; }
            final Pos pos = new Pos(Files.readAllLines(f, StandardCharsets.UTF_8));
            final int seat = Integer.parseInt(pos.h.get("seat"));
            final String kind = pos.kind();
            final String[] choice = new String[1];
            final List<String> newOpts = new ArrayList<>();
            final Map<String, String> newFp = new LinkedHashMap<>();
            final long[] dms = new long[1], ev = new long[1];
            final Tap[] tap = new Tap[1];
            final String[] restored = new String[1];
            final boolean[] counting = new boolean[1];
            final long t0 = System.nanoTime();
            TabAgent.POS_HOOK = (ctl, decide) -> {
                final Game g = ctl.getGame();
                g.subscribeToEvents(new Object() {
                    @com.google.common.eventbus.Subscribe public void any(forge.game.event.GameEvent e) { if (counting[0]) { ev[0]++; } }
                });
                // [POS2] eliminated seats lose first, so the alive players line up with the saved player blocks
                final String alive = pos.h.get("alive");
                if (alive != null) {
                    final Set<String> al = Set.of(alive.split(","));
                    for (int r = 0; r < g.getRegisteredPlayers().size(); r++) { if (!al.contains(String.valueOf(r))) { g.getRegisteredPlayers().get(r).concede(); } }
                    g.getAction().checkGameOverCondition();
                }
                // [POS2] combat steps: GameState's combat set-up is 1v1-only, so load at beginning of combat and rebuild it after
                final List<String> body = new ArrayList<>(pos.body);
                PhaseType realPhase = null;
                for (int i = 0; i < body.size(); i++) {
                    if (!body.get(i).startsWith("activephase=")) { continue; }
                    final PhaseType ph = PhaseType.smartValueOf(body.get(i).substring(12).trim());
                    if (ph == PhaseType.COMBAT_DECLARE_ATTACKERS || ph == PhaseType.COMBAT_DECLARE_BLOCKERS || ph == PhaseType.COMBAT_FIRST_STRIKE_DAMAGE) { realPhase = ph; body.set(i, "activephase=COMBAT_BEGIN"); }
                }
                final List<String[]> fd = stripFaceDown(body);      // [FEAT5] manifested / cloaked: GameState's own set-up throws
                final GameState gs = new GameState();
                gs.parse(body);
                gs.applyToGame(g);
                restoreFaceDown(g, fd);
                applyExtras(g, pos.xs);
                restoreDrawCounts(g, pos.fp);
                restored[0] = restoreLate(g, pos.xs, realPhase, "PRIORITY".equals(kind) && (realPhase == PhaseType.COMBAT_DECLARE_BLOCKERS || realPhase == PhaseType.COMBAT_FIRST_STRIKE_DAMAGE));
                final Player me = g.getPlayers().get(seat);
                g.getPhaseHandler().setPriority(me);
                final TabAgent.Ctl dc = (TabAgent.Ctl) me.getController();
                dc.gameId = Long.parseLong(pos.h.get("gameId"));
                dc.st.asked = Integer.parseInt(pos.h.get("asked"));
                newFp.putAll(fp(g));
                // [FEAT4 11-27] -Dpos.cmdzone=1: instead of deciding, ask the commander-zone choice (Tab.chooseReplacement) for every
                // commander lying in a graveyard / exile / library (its CMDZONE line gives both values); no decision is made
                // [FEAT4 11-27] -Dpos.cardlook=true: test the one-step card choice (Look1.cards) on this position: "sacrifice one of my
                // creatures" and "exile one card from my hand", the rule answer = the first card; prints the CARDLOOK lines
                if (Boolean.getBoolean("pos.cardlook")) {
                    final Player me0 = g.getPlayers().get(seat);
                    final List<Card> cr = new ArrayList<>(me0.getCreaturesInPlay());
                    final List<Card> hand = new ArrayList<>(me0.getCardsIn(ZoneType.Hand));
                    if (cr.size() > 8) { cr.subList(8, cr.size()).clear(); }
                    if (hand.size() > 8) { hand.subList(8, hand.size()).clear(); }
                    if (!cr.isEmpty()) { System.out.println("CARDLOOKCHK " + id + " sacrifice -> " + Look1.cards(me0, null, "SACRIFICE", cr, 1, 1, null, false, List.of(cr.get(0)))); }
                    if (!hand.isEmpty()) { System.out.println("CARDLOOKCHK " + id + " hand->exile -> " + Look1.cards(me0, null, "ZONE_CHANGE", hand, 1, 1, ZoneType.Exile, false, List.of(hand.get(0)))); }
                    g.setGameOver(GameEndReason.Draw);
                    return null;
                }
                // [FEAT10 11-27] -Dpos.resolve=1: instead of deciding, resolve the top stack item live with the bots' real controllers
                // (their one-step look-aheads answer the choices inside it, as in a game); prints the item and the zone sizes after
                if (Boolean.getBoolean("pos.resolve")) {
                    if (!g.getStack().isEmpty()) {
                        System.out.println("RESOLVECHK " + id + " top=" + g.getStack().peekAbility());
                        try { g.getStack().resolveStack(); } catch (RuntimeException e) { System.out.println("RESOLVECHK " + id + " threw " + e); }
                        for (Player p : g.getPlayers()) {
                            System.out.println("RESOLVECHK " + id + " seat=" + g.getPlayers().indexOf(p) + " hand=" + p.getCardsIn(ZoneType.Hand).size()
                                + " exile=" + p.getCardsIn(ZoneType.Exile).size() + " gy=" + p.getCardsIn(ZoneType.Graveyard).size());
                        }
                    } else { System.out.println("RESOLVECHK " + id + " empty stack"); }
                    g.setGameOver(GameEndReason.Draw);
                    return null;
                }
                if (Boolean.getBoolean("pos.cmdzone")) {
                    for (Player p : g.getPlayers()) {
                        for (Card cmd : p.getCommanders()) {
                            final forge.game.zone.Zone z = g.getZoneOf(cmd);
                            if (z == null || !(z.is(ZoneType.Graveyard) || z.is(ZoneType.Exile) || z.is(ZoneType.Library))) { continue; }
                            final Boolean ans = OurAi.REPL_SCORER == null ? null : OurAi.REPL_SCORER.choose(g, p, null, null, cmd);
                            System.out.println("CMDZONECHK " + id + " seat=" + g.getPlayers().indexOf(p) + " " + cmd.getName() + " in " + z.getZoneType() + " -> " + ans);
                        }
                    }
                    g.setGameOver(GameEndReason.Draw);
                    return null;
                }
                LAST.remove();
                final long d0 = System.nanoTime();
                counting[0] = true;
                if (kind.equals("CMDZONE")) {      // [FEAT5]
                    choice[0] = replayCmdZone(g, me, pos, newOpts);
                } else if (kind.equals("ATTACK")) {
                    newOpts.addAll(attackers(me));
                    Combat c = g.getCombat();
                    if (c == null) { c = new Combat(me); g.getPhaseHandler().setCombat(c); }
                    dc.declareAttackersNow(me, c);
                    choice[0] = attackOf(g, c);
                } else if (kind.equals("BLOCK")) {
                    final Combat c = g.getCombat();
                    if (c != null) {
                        newOpts.addAll(blockers(me, c));
                        dc.declareBlockersNow(me, c);
                        choice[0] = blockOf(g, c, me);
                    } else { System.out.println("POS " + id + " BLOCK without a restored combat"); }
                } else {
                    final List<SpellAbility> r = dc.decide();
                    choice[0] = r == null || r.isEmpty() ? "PASS" : canon(r.get(0));
                }
                counting[0] = false;
                dms[0] = (System.nanoTime() - d0) / 1_000_000;
                tap[0] = LAST.get();
                LAST.remove();
                if (kind.equals("PRIORITY")) { if (tap[0] != null) { newOpts.addAll(tap[0].opts); } else { newOpts.addAll(canon(dc.legalPlays())); } }
                g.setGameOver(GameEndReason.Draw);
                return null;
            };
            final Match m = match(agent, decks);
            final Game g = m.createGame();
            run(m, g);
            final long ms = (System.nanoTime() - t0) / 1_000_000;
            final JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("kind", kind);
            final String grp = kind + "/" + pos.h.getOrDefault("phase", "?") + (pos.h.getOrDefault("stack", "0").equals("0") ? "" : "/stack");
            o.addProperty("group", grp);
            if (restored[0] != null && !restored[0].isEmpty()) { o.addProperty("restore", restored[0]); }
            if (choice[0] == null) {
                System.out.println("POS " + id + " FAILED (no answer)");
                o.add("choice", null);
                res.append(gson.toJson(o)).append('\n');
                continue;
            }
            done++;
            totalMs += ms; decideMs += dms[0];
            final String live = pos.h.get("choice");
            final boolean so = newOpts.equals(pos.opts), sl = choice[0].equals(live);
            if (so) { sameOpts++; }
            if (sl) { sameLive++; }
            final int[] bg = byGroup.computeIfAbsent(grp, x -> new int[3]);
            bg[0]++; if (so) { bg[1]++; } if (sl) { bg[2]++; }
            o.addProperty("choice", choice[0]);
            o.addProperty("live_choice", live);
            o.addProperty("ms", dms[0]);
            o.addProperty("total_ms", ms);
            o.addProperty("events", ev[0]);
            o.addProperty("opts_same_as_live", so);
            final JsonArray oa = new JsonArray();
            for (String s : newOpts) { oa.add(s); }
            o.add("opts", oa);
            if (tap[0] != null) {
                final JsonArray va = new JsonArray();
                for (String[] v : tap[0].vals) {
                    final JsonObject vo = new JsonObject();
                    vo.addProperty("opt", v[0]); vo.addProperty("v", v[1]); vo.addProperty("sc", v[2]);
                    va.add(vo);
                }
                o.add("vals", va);
                o.addProperty("src", tap[0].src);
            }
            // fidelity: fingerprint fields that differ from the saved game
            final List<String> diff = new ArrayList<>();
            for (var e : pos.fp.entrySet()) {
                final String nv = newFp.get(e.getKey());
                if (!e.getValue().equals(nv == null ? null : nv.replace('\n', ' '))) {
                    diff.add(e.getKey());
                    lostFields.merge(e.getKey().replaceFirst("^p\\d\\.", "p."), 1, Integer::sum);
                    if (System.getProperty("pos.verbose") != null) { System.out.println("   " + e.getKey() + ": saved=" + e.getValue() + " | now=" + nv); }
                }
            }
            final JsonArray da = new JsonArray();
            for (String s : diff) { da.add(s); }
            o.add("fp_diff", da);
            // assertions
            final JsonArray aa = new JsonArray();
            for (String l : asserts) {
                final String t = l.trim();
                if (t.isEmpty() || t.startsWith("#")) { continue; }
                final boolean must = t.startsWith("must:");
                if (!must && !t.startsWith("must_not:")) { System.out.println("   bad assert line: " + t); continue; }
                final String what = t.substring(t.indexOf(':') + 1).trim();
                final boolean has = choice[0].toLowerCase(Locale.ROOT).contains(what.toLowerCase(Locale.ROOT));
                final boolean ok = must == has;
                if (ok) { aPass++; } else { aFail++; }
                aa.add((ok ? "PASS " : "FAIL ") + t);
                System.out.println("ASSERT " + (ok ? "PASS" : "FAIL") + " " + id + " | " + t + " | choice: " + choice[0]);
            }
            if (aa.size() > 0) { o.add("asserts", aa); }
            String vsBase = "";
            if (baseChoice.containsKey(id)) {
                compared++;
                if (!baseChoice.get(id).equals(choice[0])) {
                    changed++;
                    vsBase = " | CHANGED vs base: " + baseChoice.get(id);
                    changes.add(id + ": " + baseChoice.get(id) + "  ->  " + choice[0]);
                }
            }
            o.addProperty("changed_vs_base", !vsBase.isEmpty());
            res.append(gson.toJson(o)).append('\n');
            System.out.println("POS " + id + " " + kind + " opts " + (so ? "same" : "DIFF " + pos.opts.size() + "->" + newOpts.size()) + " live " + (sl ? "same" : "DIFF [" + live + "]")
                    + " -> " + choice[0] + " | " + dms[0] + " ms, " + ev[0] + " events (total " + ms + " ms)" + (diff.isEmpty() ? "" : " | fp diff " + diff) + vsBase + (restored[0] == null || restored[0].isEmpty() ? "" : " | " + restored[0]) + " [" + grp + "]");
        }
        TabAgent.POS_HOOK = null;
        TabAgent.SCORE_HOOK = null;
        if (out != null) { Files.createDirectories(out.toAbsolutePath().getParent()); Files.writeString(out, res.toString(), StandardCharsets.UTF_8); }
        System.out.println("POS replay: " + done + " answered of " + files.size() + ", options as live " + sameOpts + ", choice as live " + sameLive
                + ", mean decide " + (done == 0 ? 0 : decideMs / done) + " ms, mean total " + (done == 0 ? 0 : totalMs / done) + " ms" + (out == null ? "" : ", results " + out));
        if (base != null) {
            System.out.println("POS vs base " + base + ": " + changed + " of " + compared + " choices changed");
            for (String c : changes) { System.out.println("   CHANGED " + c); }
        }
        if (aPass + aFail > 0) { System.out.println("POS asserts: " + aPass + " pass, " + aFail + " fail"); }
        for (var e : byGroup.entrySet()) { System.out.println("POS group " + e.getKey() + ": " + e.getValue()[0] + " positions, options as live " + e.getValue()[1] + ", choice as live " + e.getValue()[2]); }
        System.out.println("POS fields that differ from the saved game (positions): " + lostFields);
    }
}
