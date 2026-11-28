package io.github.b077as.parsel;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PageLifecycleTest {

    private static final Duration SHORT = Duration.ofMillis(100);
    private static final Duration LONG = Duration.ofSeconds(30);

    private final List<Map<?, ?>> asked = new ArrayList<>();

    private PageLifecycle lifecycle(Duration acknowledgeWithin) {
        return new PageLifecycle((name, data) -> {
            assertEquals(PageLifecycle.CLOSE_REQUESTED, name);
            asked.add((Map<?, ?>) data);
        }, false, acknowledgeWithin);
    }

    private long lastId() {
        return (Long) asked.getLast().get("id");
    }

    private static CompletableFuture<Boolean> ask(PageLifecycle page) {
        return page.askToClose(0).toCompletableFuture();
    }

    @Test
    void closesAtOnceWhileThereIsNoPageToAsk() throws Exception {
        PageLifecycle page = lifecycle(LONG);
        assertTrue(ask(page).get(1, TimeUnit.SECONDS));
        page.attach();
        assertTrue(ask(page).get(1, TimeUnit.SECONDS), "attached but not ready yet");
        assertTrue(asked.isEmpty());
    }

    @Test
    void thePageDecidesAndHearsAboutOtherWindows() throws Exception {
        PageLifecycle page = lifecycle(LONG);
        page.ready();

        CompletableFuture<Boolean> first = page.askToClose(2).toCompletableFuture();
        assertEquals(2, asked.getLast().get("unsentElsewhere"));
        assertTrue(page.isAsking());
        assertTrue(page.acknowledge(lastId()));
        page.answer(lastId(), false);
        assertFalse(first.get(1, TimeUnit.SECONDS));
        assertFalse(page.isAsking());

        CompletableFuture<Boolean> second = ask(page);
        long old = (Long) asked.getFirst().get("id");
        assertFalse(page.acknowledge(old));
        page.answer(old, true);
        assertFalse(second.isDone());
        page.answer(lastId(), true);
        assertTrue(second.get(1, TimeUnit.SECONDS));
    }

    @Test
    void askingWhileAQuestionIsOpenWaitsForTheSameAnswer() throws Exception {
        PageLifecycle page = lifecycle(LONG);
        page.ready();
        CompletableFuture<Boolean> button = ask(page);
        CompletableFuture<Boolean> tray = ask(page);
        assertEquals(1, asked.size());
        page.answer(lastId(), true);
        assertTrue(button.get(1, TimeUnit.SECONDS));
        assertTrue(tray.get(1, TimeUnit.SECONDS));
    }

    @Test
    void aPageThatDoesNotRespondCannotKeepTheWindowOpen() throws Exception {
        PageLifecycle page = lifecycle(SHORT);
        page.ready();
        assertTrue(ask(page).get(5, TimeUnit.SECONDS));
    }

    @Test
    void aPageThatHeardTheQuestionMayTakeItsTime() throws Exception {
        PageLifecycle page = lifecycle(SHORT);
        page.ready();
        CompletableFuture<Boolean> decision = ask(page);
        page.acknowledge(lastId());
        Thread.sleep(SHORT.multipliedBy(4));
        assertFalse(decision.isDone());
        page.answer(lastId(), true);
        assertTrue(decision.get(1, TimeUnit.SECONDS));
    }

    @Test
    void aPageThatGoesAwayDropsItsQuestion() throws Exception {
        PageLifecycle page = lifecycle(LONG);
        page.ready();
        CompletableFuture<Boolean> decision = ask(page);
        page.gone();
        assertFalse(decision.get(1, TimeUnit.SECONDS));
        assertTrue(ask(page).get(1, TimeUnit.SECONDS), "nothing to ask until a page is ready again");
    }

    @Test
    void saysWhetherAPageReplacesAnEarlierOne() {
        PageLifecycle page = lifecycle(LONG);
        assertFalse(page.attach());
        assertTrue(page.attach());
        assertTrue(new PageLifecycle((name, data) -> {}, true).attach(), "a window made again");
    }
}
