package com.vitalsoft.filestudio.application;

import com.vitalsoft.filestudio.notifications.Notice;
import com.vitalsoft.filestudio.services.Autostart;
import com.vitalsoft.filestudio.services.SettingsService;
import javafx.application.Platform;

import java.awt.AWTException;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Keeps FileStudio running in the system tray when its window is closed, so the folder watcher, scheduled
 * cleanups and reminders keep working. It only does this when the person left "keep running" on and the
 * desktop has a system tray; otherwise closing the window quits, as people expect.
 */
public final class BackgroundMode implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(BackgroundMode.class.getName());
    public static final String ENABLED = "background.enabled";
    public static final String START_AT_LOGIN = "background.startAtLogin";

    private final SettingsService settings;
    private final Runnable showWindow;
    private final Runnable quit;
    private final Runnable notice;
    private TrayIcon icon;

    /**
     * @param showWindow brings the main window back (called on the FX thread)
     * @param quit       really exits (called on the FX thread)
     * @param notice     tells the person, once, that FileStudio is still running (called on the FX thread)
     */
    public BackgroundMode(SettingsService settings, Runnable showWindow, Runnable quit, Runnable notice) {
        this.settings = settings;
        this.showWindow = showWindow;
        this.quit = quit;
        this.notice = notice;
    }

    /** True when this desktop has a system tray we can use. */
    public static boolean trayAvailable() {
        try {
            return !java.awt.GraphicsEnvironment.isHeadless() && SystemTray.isSupported();
        } catch (RuntimeException | Error e) {
            return false;
        }
    }

    /** The "launched at login" flag; such a start stays hidden. */
    public static boolean isBackgroundStart(java.util.List<String> args) {
        return args.contains(Autostart.FLAG);
    }

    /** Adds the tray icon. Returns false (and does nothing else) when that is not possible. */
    public synchronized boolean install() {
        if (icon != null) {
            return true;
        }
        if (!trayAvailable()) {
            return false;
        }
        try {
            PopupMenu menu = new PopupMenu();
            MenuItem open = new MenuItem("Open FileStudio");
            open.addActionListener(e -> Platform.runLater(showWindow));
            MenuItem exit = new MenuItem("Quit FileStudio");
            exit.addActionListener(e -> Platform.runLater(quit));
            menu.add(open);
            menu.addSeparator();
            menu.add(exit);
            TrayIcon tray = new TrayIcon(image(), "FileStudio is running", menu);
            tray.setImageAutoSize(true);
            tray.addActionListener(e -> Platform.runLater(showWindow));
            SystemTray.getSystemTray().add(tray);
            icon = tray;
            Platform.setImplicitExit(false);
            return true;
        } catch (AWTException | RuntimeException | Error e) {
            LOG.log(Level.WARNING, "Could not add the tray icon", e);
            return false;
        }
    }

    public synchronized boolean installed() {
        return icon != null;
    }

    /** True when closing the window should hide it instead of quitting. */
    public synchronized boolean hideOnClose() {
        return icon != null && settings.getBoolean(ENABLED);
    }

    /** Called when the window was hidden to the tray. The first time, says that FileStudio keeps running. */
    public void hidden() {
        if (!settings.getBoolean("background.noticeShown")) {
            settings.set("background.noticeShown", true);
            notice.run();
        }
    }

    /** Applies the start-at-login setting. Returns an explanation when it could not be done, otherwise null. */
    public static String applyStartAtLogin(boolean enable, Path home, String appData) {
        String launcher = Autostart.launcher();
        if (launcher == null) {
            return enable ? "Start at login works in the installed app. This copy was started from a build folder." : null;
        }
        try {
            Autostart.Entry entry = Autostart.entry(Autostart.currentOs(), launcher, home, appData);
            if (enable) {
                Autostart.enable(entry);
            } else {
                Autostart.disable(entry);
            }
            return null;
        } catch (IllegalArgumentException | IOException e) {
            return "Could not change start at login: " + e.getMessage();
        }
    }

    public static String applyStartAtLogin(boolean enable) {
        return applyStartAtLogin(enable, Path.of(System.getProperty("user.home")), System.getenv("APPDATA"));
    }

    /** A plain round icon with an F, drawn here so no image file is needed. */
    static BufferedImage image() {
        BufferedImage img = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(new Color(0x2f, 0x6f, 0xd0));
        g.fillOval(1, 1, 30, 30);
        g.setColor(Color.WHITE);
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 20));
        g.drawString("F", 10, 24);
        g.dispose();
        return img;
    }

    @Override
    public synchronized void close() {
        if (icon != null) {
            try {
                SystemTray.getSystemTray().remove(icon);
            } catch (RuntimeException ignored) {
                // The process is ending.
            }
            icon = null;
        }
    }
}
