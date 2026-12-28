package io.github.b077as.parsel;

import io.github.b077as.parsel.settings.SettingsStore.Settings;
import io.github.b077as.jolt.Placeholder;
import io.github.b077as.jolt.Placeholder.Block;

import java.time.Duration;

/**
 * What the main window shows while the web view starts (Jolt's {@link Placeholder}, drawn by the operating system): the frame of
 * the mail screen, so the window is on screen a fraction of a second after launch and the page then fills in the same places.
 *
 * <p>Mirrors the fixed geometry of {@code Toolbar.vue}, {@code Sidebar.vue} and {@code MessageList.vue}: a 48px toolbar, the 256px
 * sidebar, and the message list at its saved width. The colours are the tokens of {@code tokens.css}; change them together. The
 * reader stays empty: what it holds is only known once the page has read the mail.
 */
final class Skeleton {

    private static final int TOOLBAR = 48;
    private static final int SIDEBAR = 256;

    /** The colours of one theme, from {@code tokens.css}. */
    private record Palette(int bg, int side, int raised, int border, int line) {
        static final Palette DARK = new Palette(0x1A1A19, 0x141413, 0x222221, 0x2D2D2B, 0x2A2A28);
        static final Palette LIGHT = new Palette(0xFCFCFB, 0xF3F3F1, 0xFFFFFF, 0xE2E2DE, 0xE4E4E0);
    }

    private Skeleton() {}

    /**
     * The placeholder for these settings, or {@code null} on the first run: the theme is not known before the page has looked at the
     * system's preference once, and a light skeleton before a dark page (or the reverse) would be a worse flash than none.
     */
    static Placeholder of(Settings saved, Duration revealTimeout) {
        if (saved.scheme() == null) {
            return null;
        }
        Palette p = "dark".equals(saved.scheme()) ? Palette.DARK : Palette.LIGHT;
        int list = saved.listWidth();
        Placeholder skeleton = Placeholder.create()
                .withBackgroundColor(p.bg())
                .withRevealTimeout(revealTimeout)
                // the toolbar with its bottom border, and the sidebar with its right one
                .withBlock(Block.of(p.side()).left(0).top(0).right(0).height(TOOLBAR))
                .withBlock(Block.of(p.border()).left(0).top(TOOLBAR - 1).right(0).height(1))
                .withBlock(Block.of(p.side()).left(0).top(TOOLBAR).bottom(0).width(SIDEBAR))
                .withBlock(Block.of(p.border()).left(SIDEBAR - 1).top(0).bottom(0).width(1))
                // the account switcher: its square and two lines
                .withBlock(Block.at(18, 10, 26, 26, p.line()).radius(5))
                .withBlock(Block.at(52, 13, 90, 8, p.line()).radius(2))
                .withBlock(Block.at(52, 27, 130, 8, p.line()).radius(2))
                // the search field (border, then fill: a block has no outline)
                .withBlock(Block.at(SIDEBAR + 14, 8, 560, 32, p.border()).radius(6))
                .withBlock(Block.at(SIDEBAR + 15, 9, 558, 30, p.raised()).radius(5))
                // the compose button
                .withBlock(Block.at(10, TOOLBAR + 10, SIDEBAR - 21, 32, p.line()).radius(6))
                // the message list's right border and its title
                .withBlock(Block.of(p.border()).left(SIDEBAR + list - 1).top(TOOLBAR).bottom(0).width(1))
                .withBlock(Block.at(SIDEBAR + 12, TOOLBAR + 16, 80, 12, p.line()).radius(2));
        // folders in the sidebar
        int[] folders = {64, 48, 56, 44, 72};
        for (int i = 0; i < folders.length; i++) {
            int y = TOOLBAR + 52 + i * 31;
            skeleton = skeleton.withBlock(Block.at(20, y + 8, 14, 14, p.line()).radius(3))
                    .withBlock(Block.at(44, y + 10, folders[i], 10, p.line()).radius(2));
        }
        // messages: sender, subject, preview
        for (int i = 0; i < 6; i++) {
            int y = TOOLBAR + 56 + i * 76;
            skeleton = skeleton.withBlock(Block.at(SIDEBAR + 12, y + 12, 120, 10, p.line()).radius(2))
                    .withBlock(Block.at(SIDEBAR + 12, y + 32, list - 90, 10, p.line()).radius(2))
                    .withBlock(Block.at(SIDEBAR + 12, y + 52, list - 40, 8, p.line()).radius(2))
                    .withBlock(Block.of(p.border()).left(SIDEBAR).top(y + 75).width(list - 1).height(1));
        }
        return skeleton;
    }
}
