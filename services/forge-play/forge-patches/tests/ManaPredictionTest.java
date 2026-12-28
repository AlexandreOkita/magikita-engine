import deckbench.bridge.HeadlessPlatform;
import forge.StaticData;
import forge.ai.ComputerUtilMana;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.ability.AbilityKey;
import forge.game.ability.effects.ReplaceManaEffect;
import forge.util.SimMark;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

import java.util.List;

/** Compare a bounded payment probe with the full prediction, including mixed-color production. */
public final class ManaPredictionTest {
    private static Card add(Player p, String name) {
        Card c = Card.fromPaperCard(StaticData.instance().getCommonCards().getCard(name), p);
        p.getZone(ZoneType.Battlefield).add(c);
        c.setSickness(false);
        return c;
    }

    public static void main(String[] args) throws Exception {
        HeadlessPlatform.initialize(args[0]);
        var game = new Match(new GameRules(GameType.Commander), List.of(), "mana").createGame();
        var p = new Player("owner", game, 1);
        game.getPlayers().add(p);
        var source = add(p, "Azorius Chancery").getManaAbilities().get(0);
        source.setActivatingPlayer(p);
        var predict = ComputerUtilMana.class.getDeclaredMethod("predictMana", SpellAbility.class,
                Player.class, ManaCostShard.class, ManaCostBeingPaid.class);
        predict.setAccessible(true);
        var pay = ComputerUtilMana.class.getDeclaredMethod("payMultipleMana", ManaCostBeingPaid.class,
                String.class, Player.class);
        pay.setAccessible(true);
        for (int n = 0; n <= 32; n++) {
            if (n > 0) add(p, "Mana Reflection");
            if (n > 5 && n < 30) continue;
            for (String cost : List.of("1", "W W W", "U U U", "2 W U", "2/W U", "3 B", "C")) {
                var probe = new ManaCostBeingPaid(new ManaCost(cost));
                var full = new ManaCostBeingPaid(probe);
                String limited = (String) predict.invoke(null, source, p, ManaCostShard.WHITE, probe);
                if (limited.length() > 4 * probe.getConvertedManaCost()) throw new AssertionError("unbounded: " + cost);
                // Sixteen copies suffice for all of these costs. Calling the
                // full predictor with 30 doublers would exceed a Java string.
                String expected = n > 5 ? "W U ".repeat(16).trim()
                        : ComputerUtilMana.predictMana(source, p, ManaCostShard.WHITE);
                if (n <= 5 && expected.split(" ").length != (2 << n)) throw new AssertionError("full: " + expected);
                pay.invoke(null, probe, limited, p);
                pay.invoke(null, full, expected, p);
                for (ManaCostShard shard : ManaCostShard.values()) {
                    if (probe.getUnpaidShards(shard) != full.getUnpaidShards(shard)) {
                        throw new AssertionError(n + " " + cost + " " + shard);
                    }
                }
            }
        }
        // The guard runs before a new string can replace the original.
        var re = add(p, "Mana Reflection").getReplacementEffects().get(0);
        var sa = re.getOverridingAbility();
        sa.setReplacementEffect(re);
        sa.setActivatingPlayer(p);
        var params = AbilityKey.mapFromAffected(sa.getHostCard());
        sa.setReplacingObject(AbilityKey.OriginalParams, params);
        sa.setReplacingObject(AbilityKey.Mana, "W U");
        var effect = new ReplaceManaEffect();
        final class Cancel extends Error {}
        try {
            SimMark.depth(2, size -> {
                if (size != 7) throw new AssertionError("size " + size);
                throw new Cancel();
            });
            effect.resolve(sa);
            throw new AssertionError("simulated replacement ran past the budget");
        } catch (Cancel expected) {
            if (params.containsKey(AbilityKey.Mana)) throw new AssertionError("partially applied");
        } finally {
            SimMark.depth(0);
        }
        effect.resolve(sa);
        if (!"W U W U".equals(params.get(AbilityKey.Mana))) throw new AssertionError("live production changed");
        System.out.println("Mana prediction checks passed");
    }
}