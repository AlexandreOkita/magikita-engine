// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiBase;
import forge.model.FModel;
import forge.localinstance.properties.ForgePreferences.FPref;
import java.lang.reflect.Proxy;
import javax.swing.SwingUtilities;

/** Reuses Forge's EDT contract without creating windows or silently answering dialogs. */
public final class HeadlessPlatform {
    private static boolean initialized;
    public static synchronized void initialize(String assets) {
        if (initialized) return;
        System.setProperty("java.awt.headless", "true");
        GuiBase.setInterface((IGuiBase) Proxy.newProxyInstance(IGuiBase.class.getClassLoader(), new Class<?>[]{IGuiBase.class}, (proxy, method, args) -> {
            return switch (method.getName()) {
                case "isRunningOnDesktop" -> true;
                case "isLibgdxPort", "hasNetGame", "isSupportedAudioFormat" -> false;
                case "getCurrentVersion" -> "DeckBench development bridge";
                case "getAssetsDir" -> assets.endsWith("/") ? assets : assets + "/";
                case "isGuiThread" -> SwingUtilities.isEventDispatchThread();
                case "invokeInEdtLater" -> { SwingUtilities.invokeLater((Runnable) args[0]); yield null; }
                case "invokeInEdtNow", "invokeInEdtAndWait" -> {
                    if (SwingUtilities.isEventDispatchThread()) ((Runnable) args[0]).run();
                    else SwingUtilities.invokeAndWait((Runnable) args[0]);
                    yield null;
                }
                case "getAvatarCount", "getSleevesCount" -> 1;
                case "encodeSymbols" -> args[0];
                case "showBugReportDialog" -> { System.err.println("Forge error: " + args[0] + "\n" + args[1]); yield null; }
                case "preventSystemSleep", "clearImageCache", "vibrate", "vibrateController" -> null;
                case "toString" -> "DeckBench headless platform";
                default -> throw new UnsupportedOperationException("Headless platform: " + method.getName());
            };
        }));
        // Nauctis prints a land type this Forge does not list yet, and it drops the types it does not know.
        forge.card.CardType.Constant.LAND_TYPES.add("Reef");
        FModel.initialize(null, prefs -> {
            prefs.setPref(FPref.UI_LANGUAGE, "en-US");
            prefs.setPref(FPref.DECKGEN_CARDBASED, false);
            // All card scripts load at start-up by default (2026-11-27): about 2x faster on busy boards (Forge 2.0.15+'s
            // lazy loader rescans every edition on repeated lookups) for about 110 MB more live heap (peak after GC 354 MB
            // in a 24-turn busy 2v2 game at -Xmx1500m; lab notes/engine_patches.md). -Dforge.lazy=true = lazy loading.
            prefs.setPref(FPref.LOAD_CARD_SCRIPTS_LAZILY, System.getProperty("forge.lazy", "false"));
            prefs.setPref(FPref.MULLIGAN_RULE, "London");
            return null;
        });
        initialized = true;
    }
    private HeadlessPlatform() {}
}
