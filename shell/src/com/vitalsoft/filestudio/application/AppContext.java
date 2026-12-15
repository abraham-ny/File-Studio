package com.vitalsoft.filestudio.application;

import com.vitalsoft.filestudio.runtime.JobManager;
import com.vitalsoft.filestudio.runtime.ModuleDescriptor;
import com.vitalsoft.filestudio.services.Database;
import com.vitalsoft.filestudio.services.JobHistory;
import com.vitalsoft.filestudio.services.MarketplaceService;
import com.vitalsoft.filestudio.services.ModuleRegistry;
import com.vitalsoft.filestudio.services.ServiceManager;
import com.vitalsoft.filestudio.services.TelemetryService;
import com.vitalsoft.filestudio.services.ModuleSettings;
import com.vitalsoft.filestudio.services.Presets;
import com.vitalsoft.filestudio.services.RecentFolders;
import com.vitalsoft.filestudio.services.SessionStore;
import com.vitalsoft.filestudio.services.CleanupManager;
import com.vitalsoft.filestudio.services.ReminderService;
import com.vitalsoft.filestudio.services.SettingsService;
import com.vitalsoft.filestudio.services.ShareManager;
import com.vitalsoft.filestudio.services.StorageSummary;
import com.vitalsoft.filestudio.services.UpdateService;
import com.vitalsoft.filestudio.services.WatchManager;
import com.vitalsoft.filestudio.services.WatchStore;
import com.vitalsoft.filestudio.notifications.NotificationCenter;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/** The shell's services, created once and passed to whoever needs them. */
public record AppContext(Path dataDir, Database database, Presets presets, SettingsService settings,
                         RecentFolders recentFolders, SessionStore session, ModuleRegistry registry,
                         JobHistory history, JobManager jobs, ModuleSettings moduleSettings,
                         WatchStore watch, NotificationCenter notifications, WatchManager watcher,
                         CleanupManager cleanup, ReminderService reminders, StorageSummary storage,
                         ShareManager share, UpdateService updates, MarketplaceService marketplace, ServiceManager services,
                         TelemetryService telemetry)
        implements AutoCloseable {

    /** Folders searched for installed modules: -Dfilestudio.modules, else "modules" beside the application. */
    public static List<Path> defaultModuleRoots() {
        String property = System.getProperty("filestudio.modules");
        if (property != null) {
            return Arrays.stream(property.split(Pattern.quote(File.pathSeparator))).map(Path::of).toList();
        }
        try {
            Path code = Path.of(AppContext.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return List.of(code.resolveSibling("modules"));
        } catch (java.net.URISyntaxException | RuntimeException e) {
            return List.of();
        }
    }

    /** The updater program: -Dfilestudio.updater (a folder or the file), else "updater" beside the application. */
    static Path updaterPath() {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        String name = windows ? "updater.exe" : "updater";
        String property = System.getProperty("filestudio.updater");
        try {
            Path folder = property != null ? Path.of(property)
                    : Path.of(AppContext.class.getProtectionDomain().getCodeSource().getLocation().toURI()).resolveSibling("updater");
            return Files.isDirectory(folder) ? folder.resolve(name) : folder;
        } catch (java.net.URISyntaxException | RuntimeException e) {
            return null;
        }
    }

    /** Updated modules are installed into the first module folder, where the originals live. */
    static Path updateModulesDir(List<Path> moduleRoots) {
        return moduleRoots.isEmpty() ? Path.of("modules") : moduleRoots.get(0);
    }

    public static AppContext open(Path dataDir) throws SQLException, java.io.IOException {
        return open(dataDir, moduleRoots(dataDir));
    }

    /**
     * Where modules are read from. A packaged build sets -Dfilestudio.bundledModules to its read-only module folder;
     * FileStudio then works from a copy kept in the data folder (see {@link ModuleSeeder}) so that updates can be written.
     */
    public static List<Path> moduleRoots(Path dataDir) {
        String bundled = System.getProperty("filestudio.bundledModules");
        if (bundled == null || bundled.isBlank()) {
            return defaultModuleRoots();
        }
        Path target = dataDir.resolve("modules");
        ModuleSeeder.Result r = ModuleSeeder.seed(Path.of(bundled), target, FileStudioApp.VERSION);
        r.problems().forEach(p -> java.util.logging.Logger.getLogger(AppContext.class.getName()).warning("Module copy: " + p));
        return List.of(target);
    }

    public static AppContext open(Path dataDir, List<Path> moduleRoots) throws SQLException, java.io.IOException {
        Presets presets = Presets.load();
        Database database = Database.open(dataDir.resolve("filestudio.db"));
        try {
            SettingsService settings = new SettingsService(database, presets.defaultSettings());
            RecentFolders recent = new RecentFolders(database, () -> settings.getInt("general.recentLimit", 0, 50));
            ModuleRegistry registry = new ModuleRegistry(database, presets, ModuleDescriptor.scan(moduleRoots));
            JobHistory history = new JobHistory(database);
            history.recoverInterrupted();
            history.prune(settings.getInt("files.historyDays", 0, 3650));
            TelemetryService telemetry = new TelemetryService(settings, FileStudioApp.VERSION, dataDir.resolve("telemetry"));
            JobManager jobs = new JobManager(telemetry.jobStore(history),
                    Duration.ofSeconds(settings.getInt("jobs.cancelTimeoutSeconds", 1, 120)));
            WatchStore watch = new WatchStore(database);
            NotificationCenter notifications = new NotificationCenter(settings, database);
            notifications.prune(settings.getInt("notifications.historyDays", 1, 3650));
            ServiceManager serviceManager = new ServiceManager(jobs, registry, settings, dataDir.resolve("services"));
            WatchManager watcher = new WatchManager(watch, settings, registry, serviceManager, notifications);
            CleanupManager cleanup = new CleanupManager(settings, registry, jobs, notifications, watch,
                    dataDir.resolve("journals"), dataDir.resolve("quarantine"));
            UpdateService updateService = new UpdateService(updaterPath(), dataDir.resolve("updates"), updateModulesDir(moduleRoots), settings,
                    FileStudioApp.VERSION, notifications);
            updateService.setObserver(r -> telemetry.update(r.id(), !r.status().equals("failed")));
            MarketplaceService market = new MarketplaceService(settings, updateService, dataDir.resolve("marketplace-catalog.json"), FileStudioApp.VERSION);
            market.setObserver(telemetry::market);
            return new AppContext(dataDir, database, presets, settings, recent, new SessionStore(database),
                    registry, history, jobs, new ModuleSettings(database), watch, notifications, watcher, cleanup,
                    new ReminderService(settings, history, watch, registry, notifications),
                    new StorageSummary(settings, registry, jobs),
                    new ShareManager(settings, registry, jobs, notifications, watch),
                    updateService,
                    market, serviceManager, telemetry);
        } catch (SQLException | RuntimeException e) {
            database.close();
            throw e;
        }
    }

    /** Where mutating workers write their undo records. */
    public Path journalDir() {
        return dataDir.resolve("journals");
    }

    /** Where the Duplicate Finder puts extra copies. Nothing there is ever deleted by FileStudio. */
    public Path quarantineDir() {
        return dataDir.resolve("quarantine");
    }

    /** Stops workers, waits for pending writes, then closes the database. */
    @Override
    public void close() {
        updates.close();
        share.close();
        storage.close();
        reminders.close();
        cleanup.close();
        watcher.close();
        services.close();
        jobs.close();
        telemetry.close();
        database.close();
    }
}
