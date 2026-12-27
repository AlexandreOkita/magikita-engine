// SPDX-License-Identifier: GPL-3.0-or-later
package deckbench.bridge;

import org.junit.jupiter.api.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class HostPanelTest {
    private final ByteArrayOutputStream told = new ByteArrayOutputStream();
    private final HostPanel panel = new HostPanel(new PrintStream(told, true, StandardCharsets.UTF_8));
    private java.util.List<String> lines() { return told.toString(StandardCharsets.UTF_8).lines().toList(); }

    @Test void eachChangeIsOneMarkedLine() {
        panel.state("starting");
        panel.confirm("K7QM", "http://localhost/play/computer?pair=1");
        panel.game(0, 0); panel.game(4, 1); panel.game(4, 1); panel.game(4, 2);
        assertEquals(java.util.List.of("@host {\"state\":\"starting\"}",
            "@host {\"state\":\"confirm\",\"code\":\"K7QM\",\"page\":\"http://localhost/play/computer?pair=1\"}",
            "@host {\"game\":{\"players\":0,\"turn\":0}}", "@host {\"game\":{\"players\":4,\"turn\":1}}", "@host {\"game\":{\"players\":4,\"turn\":2}}"), lines());
    }
    @Test void theAppsCommandsArriveAndItsEndIsNoticed() throws Exception {
        var app = new PipedOutputStream(); var gone = new CountDownLatch(1);
        panel.listen(new PipedInputStream(app), gone::countDown);
        var waiting = CompletableFuture.runAsync(() -> { try { panel.awaitAgain(); } catch (InterruptedException stopped) { throw new RuntimeException(stopped); } });
        Thread.sleep(100);
        app.write("retry\nother\n".getBytes()); app.flush();
        assertThrows(TimeoutException.class, () -> waiting.get(1500, TimeUnit.MILLISECONDS), "Only \"again\" asks for another code");
        app.write("again\n".getBytes()); app.flush();
        waiting.get(5, TimeUnit.SECONDS);
        assertEquals(1, gone.getCount());
        app.close();
        assertTrue(gone.await(5, TimeUnit.SECONDS));
    }
}
