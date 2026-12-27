// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * A browser reaches the table directly with a ticket the site signs after checking the player's seat: match, seat and
 * expiry, signed with the bridge token both sides already share. The format must match lib/play/tickets.ts.
 * Seat 4 (MatchSession.SPECTATOR) is someone watching: it may read the table's public view and nothing else.
 */
final class Tickets {
    record Ticket(String match, int seat, long expires) {}
    private Tickets() {}
    static String sign(byte[] key, String match, int seat, long expires) {
        return match + "." + seat + "." + expires + "." + mac(key, match, seat, expires);
    }
    /** Null unless the ticket is well formed, signed with this key and not expired. */
    static Ticket verify(byte[] key, String ticket, long now) {
        if (ticket == null || ticket.length() > 200) return null;
        String[] parts = ticket.split("\\.");
        if (parts.length != 4 || !parts[0].matches("[a-f0-9-]{36}") || !parts[1].matches("[0-4]") || !parts[2].matches("[0-9]{1,15}")) return null;
        int seat = Integer.parseInt(parts[1]);
        long expires = Long.parseLong(parts[2]);
        String expected = mac(key, parts[0], seat, expires);
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), parts[3].getBytes(StandardCharsets.UTF_8))) return null;
        return expires < now ? null : new Ticket(parts[0], seat, expires);
    }
    private static String mac(byte[] key, String match, int seat, long expires) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] digest = mac.doFinal(("deckbench-play-ticket-v1:" + match + ":" + seat + ":" + expires).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (java.security.GeneralSecurityException error) { throw new IllegalStateException(error); }
    }
}
