// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import org.graalvm.webimage.api.JS;

/** What the script around the engine gives it, on globalThis.forgePage. Only text and numbers can cross. */
final class Page {
    private Page() {}
    /** The match to play, as BrowserTable.main describes it. */
    @JS.Coerce @JS("return globalThis.forgePage.start();") static native String start();
    /** The card data (pack.mjs), two bytes to a character: handing over a number at a time took half a minute. */
    @JS.Coerce @JS("return globalThis.forgePage.data.length;") static native int dataLength();
    @JS.Coerce @JS(args = {"from", "to"}, value = "return String.fromCharCode.apply(null, globalThis.forgePage.data.subarray(from, to));")
    static native String data(int from, int to);
    /** The next request from the table, { n, action, body }, or an empty text. */
    @JS.Coerce @JS("return globalThis.forgePage.next();") static native String next();
    /** The answer to request n, as the server's status and body. */
    @JS.Coerce @JS(args = {"n", "status", "body"}, value = "globalThis.forgePage.reply(n, status, body);") static native void reply(int n, int status, String body);
    /** The table changed. */
    @JS.Coerce @JS(args = "view", value = "globalThis.forgePage.view(view);") static native void view(String view);
    /** The game ended: what the server would send the history. */
    @JS.Coerce @JS(args = "result", value = "globalThis.forgePage.result(result);") static native void result(String result);
    /** A turn begins: the game up to here, to go on from in a later start(). It replaces the one before. A page may do without. */
    @JS.Coerce @JS(args = "save", value = "globalThis.forgePage.save?.(save);") static native void save(String save);
    /** The match could not start, or the engine stopped for good. */
    @JS.Coerce @JS(args = "why", value = "globalThis.forgePage.failed(why);") static native void failed(String why);
    /** Blocks for that long, or until there is a request. */
    @JS.Coerce @JS(args = "ms", value = "globalThis.forgePage.wait(ms);") static native void pause(double ms);
}
