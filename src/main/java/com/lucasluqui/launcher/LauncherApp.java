package com.lucasluqui.launcher;

import com.lucasluqui.dialog.Dialog;
import com.lucasluqui.discord.DiscordPresenceClient;
import com.lucasluqui.download.DownloadManager;
import com.lucasluqui.download.data.URLDownloadQueue;
import com.lucasluqui.launcher.changelog.data.Release;
import com.lucasluqui.launcher.changelog.ui.ChangelogUI;
import com.lucasluqui.launcher.playercount.ui.PlayerCountUI;
import com.lucasluqui.launcher.editor.ui.EditorsUI;
import com.lucasluqui.launcher.mod.ui.ModListUI;
import com.lucasluqui.launcher.setting.ui.SettingsUI;
import com.lucasluqui.launcher.ui.*;
import com.lucasluqui.launcher.flamingo.FlamingoManager;
import com.lucasluqui.launcher.mod.ModManager;
import com.lucasluqui.launcher.setting.Settings;
import com.lucasluqui.launcher.setting.SettingsManager;
import com.lucasluqui.swing.Scale;
import com.lucasluqui.util.*;

import com.google.inject.*;

import net.sf.image4j.codec.ico.ICOEncoder;

import org.apache.commons.io.FileUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import oshi.SystemInfo;
import oshi.hardware.*;
import oshi.software.os.OperatingSystem;

import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.Logger;

import static com.lucasluqui.launcher.Log.log;

@Singleton
public class LauncherApp
{
  public LauncherApp ()
  {
    this._args = null;
    this._injector = null;
  }

  public LauncherApp (String[] args, Injector injector)
  {
    this._args = args;
    this._injector = injector;
  }

  public static void main (String[] args)
  {
    Injector injector = Guice.createInjector(new LauncherModule());
    LauncherApp app = new LauncherApp(args, injector);
    injector.injectMembers(app);

    app.init();
  }

  @SuppressWarnings("ConstantConditions")
  private void init ()
  {
    // This goes first, another instance might be running, and we don't want to mess with its files (e.g. logs).
    boolean instanceLocked = acquireInstanceLock();

    if (instanceLocked) setupLogging();
    log.info(BuildConfig.getName() + " started. Running version: " + BuildConfig.getVersion());

    // Just what's needed to be able to show localized and styled dialogs.
    _ctx.init(this);
    _settingsManager.init();
    if (Boolean.parseBoolean(_settingsManager.getValue("launcher.debug"))) setupDebugLogging();
    _localeManager.init();
    setupUIScale();
    Fonts.setup();
    Stylesheet.setup();

    if (!instanceLocked) {
      log.warning("Another launcher instance is already running");
      blockStartup("error.launcher_already_running");
      return;
    }

    // A regular game client started without us is fine, but regular launches have to wait until it closes.
    // Alt Mode clients can run alongside a regular one, so they don't get in the way.
    Set<Integer> gamePids = ProcessUtil.findJavaProcesses(LauncherGlobals.GAME_MAIN_CLASS, LauncherGlobals.ALT_MODE_ARG);
    boolean gameRunning = gamePids != null && !gamePids.isEmpty();
    if (gameRunning) log.warning("The game is already running", "pids", gamePids);

    InstanceBeacon.listen(this::popBackUp);

    logVMInfo();
    logGameVMInfo();
    logHostInfo();
    setupHTTPSProtocol();
    checkTempDir();
    checkDirectories();

    initManagers();

    checkStartLocation();
    checkShortcut();

    maybeInitUI();

    if (!this.requiresJVMPatch() && !this.requiresUpdate()) {
      LauncherUI launcherUI = this.getUI(LauncherUI.class);
      if (gameRunning) launcherUI.eventHandler.blockLaunchUntilGameCloses();

      // Up on screen as soon as the main window is ready, the rest gets built while it is.
      SwingUtilities.invokeLater(() -> {
        launcherUI.keepUpOnBoot(BOOT_KEEP_UP_DURATION);
        launcherUI.switchVisibility();
      });
      initSecondaryUI();

      // Only once every UI is ready.
      initFinished();

      // Other windows can end up above ours while the rest is being set up, so come back on top once done.
      SwingUtilities.invokeLater(() -> {
        if (!launcherUI.guiFrame.isActive()) launcherUI.bringToFront();
      });
    }
  }

  /**
   * Makes sure this is the only launcher instance running for this game directory. The lock is let go
   * by the system as soon as this process ends. If another instance is running hidden away in the tray,
   * it pops back up and this one exits right away.
   *
   * @return Whether we got the lock. Also true if locking isn't possible at all, so we don't get in the way.
   */
  private boolean acquireInstanceLock ()
  {
    try {
      Path lockPath = Paths.get(LauncherGlobals.USER_DIR, "KnightLauncher.lock");
      FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);

      // When restarting (updates, Java VM patching) the previous instance starts this one right before exiting,
      // so give it a moment to let go of the lock. It stops answering once exiting, so it won't get summoned.
      long deadline = System.currentTimeMillis() + INSTANCE_LOCK_TIMEOUT;
      while (true) {
        _instanceLock = channel.tryLock();
        if (_instanceLock != null) return true;
        Boolean shown = InstanceBeacon.summon();
        if (shown != null && shown) {
          log.info("Another launcher instance is already running, popped it back up");
          System.exit(0);
        }
        // It answered but isn't hidden away, so it's sticking around and there's no point waiting.
        if (shown != null || System.currentTimeMillis() >= deadline) {
          channel.close();
          return false;
        }
        Thread.sleep(250);
      }
    } catch (Exception e) {
      log.error("Failed to acquire instance lock", e);
      return true;
    }
  }

  /**
   * Brings the launcher back up from the tray, as asked by another instance.
   *
   * @return Whether it was hidden away and is now coming back up.
   */
  private boolean popBackUp ()
  {
    // Not there yet while updating or patching the Java VM, which never hide away anyway.
    BaseUI launcherUI = _uiMap.get(LauncherUI.class);
    return launcherUI != null && ((LauncherUI) launcherUI).eventHandler.popBackUp();
  }

  /**
   * Lets the user know why the launcher can't start, then exits.
   */
  private void blockStartup (String messageKey)
  {
    Dialog.push(_localeManager.getValue(messageKey), JOptionPane.WARNING_MESSAGE);
    System.exit(0);
  }

  private void initManagers ()
  {
    _modManager.init();
    _flamingoManager.init();
    _moduleManager.init();
    _cacheManager.init();
    _downloadManager.init();
    _keyboardController.init();
    _runtimeManager.init();

    if (SystemUtil.isARM() || SystemUtil.isMac()) {
      _discordPresenceClient.init("0", true);
    } else {
      _discordPresenceClient.init(LauncherGlobals.RPC_CLIENT_ID, false);
    }
  }

  /**
   * Applies the UI scale picked in settings. It has to happen before any font or UI is created,
   * which is why changing it needs a restart.
   */
  private void setupUIScale ()
  {
    // Never bigger than what fits on screen, which might have changed since it was picked.
    int percent = Math.max(LauncherGlobals.UI_SCALE_MIN, Math.min(Settings.uiScale, getMaxUIScale()));
    if (percent != Settings.uiScale) log.info("UI scale doesn't fit the screen, lowering it", "from", Settings.uiScale, "to", percent);

    Scale.init(percent / 100f);

    // FlatLaf scales its own parts (borders, arcs, checkboxes, scrollbars...) to match. Left alone at 100%,
    // so it keeps working as it always did.
    if (percent != 100) System.setProperty("flatlaf.uiScale", String.valueOf(percent / 100f));
    log.info("UI scale", "scale", percent);
  }

  /**
   * The biggest UI scale, in percent and in UI_SCALE_STEP steps, at which the main window still fits on screen.
   */
  public static int getMaxUIScale ()
  {
    int fits = (int) Math.floor(Scale.maxFactorFor(LauncherUI.WIDTH, LauncherUI.HEIGHT) * 100);
    fits -= fits % LauncherGlobals.UI_SCALE_STEP;
    return Math.max(LauncherGlobals.UI_SCALE_MIN, Math.min(LauncherGlobals.UI_SCALE_MAX, fits));
  }

  private void maybeInitUI ()
  {
    if (this.requiresJVMPatch()) {
      this.initJVMPatcher();
    } else if (this.requiresUpdate()) {
      this.initUpdater();
    } else {
      this.initUI();
    }
  }

  /**
   * Builds the main window only, so it can be shown right away. See {@link #initSecondaryUI()} for the rest.
   */
  private void initUI ()
  {
    this.initUI(LauncherUI.class);
  }

  /**
   * Builds the UIs behind the main window, each in its own go on the EDT so the main window
   * can paint and respond in between. Anything needing one of them sooner gets it built on the spot, see {@link #getUI}.
   */
  private void initSecondaryUI ()
  {
    for (Class<? extends BaseUI> clazz : SECONDARY_UIS) {
      this.initUI(clazz);
    }
  }

  /**
   * Builds and registers the given UI on the EDT, unless it's there already.
   *
   * @return The UI, or null if it couldn't be built.
   */
  private <T extends BaseUI> T initUI (Class<T> clazz)
  {
    if (SwingUtilities.isEventDispatchThread()) return buildUI(clazz);

    AtomicReference<T> ui = new AtomicReference<>();
    try {
      EventQueue.invokeAndWait(() -> ui.set(buildUI(clazz)));
    } catch (Exception e) {
      log.error(e);
    }
    return ui.get();
  }

  private <T extends BaseUI> T buildUI (Class<T> clazz)
  {
    BaseUI existing = _uiMap.get(clazz);
    if (existing != null) return clazz.cast(existing);

    // A UI asking for itself while being built would otherwise build itself forever.
    if (!_uiBuilding.add(clazz)) return null;
    try {
      T ui = _injector.getInstance(clazz);
      ui.init();
      this.registerUI(ui);
      return ui;
    } catch (Exception e) {
      log.error(e);
      return null;
    } finally {
      _uiBuilding.remove(clazz);
    }
  }

  private void initFinished ()
  {
    _moduleManager.loadModules();

    _runtimeManager.maybeUpdateRuntimeInBackground();

    checkGetdown();

    if (!FileUtil.fileExists(LauncherGlobals.USER_DIR + "/KnightLauncher/modules/safeguard/bundle.zip")) {
      _modManager.extractSafeguard();
    }

    _flamingoManager.updateServerList();

    loadOnline();

    // Only re-check installed mods if we got a different selected server.
    if (!_flamingoManager.getSelectedServer().isOfficial())
      ThreadingUtil.start("ModCheck", _modManager::checkInstalled);

    _discordPresenceClient.setDetails(_localeManager.getValue("presence.ready"));
  }

  private void initJVMPatcher ()
  {
    try {
      EventQueue.invokeAndWait(() -> {
        try {
          JVMPatcher jvmPatcher = _injector.getInstance(JVMPatcher.class);

          final String path;
          final boolean legacy;

          if (_args.length > 1) {
            // If there are more than one argument, it means this is a forced JVM patch, and there's extra info we should parse.
            // Set the path dir to wherever we're being forced to patch to, and set legacy to only allow legacy JVMs.
            // This is primarily used for patching when a third party server was selected.
            path = _args[1];
            legacy = Boolean.parseBoolean(_args[2]);
          } else {
            // Organic JVM patch.
            path = LauncherGlobals.USER_DIR;

            // If the game's Java VM version is 8 or lower, mark it as legacy so that only
            // legacy Java VMs are offered to patch.
            legacy = JavaUtil.isLegacy();
          }
          jvmPatcher.init(path, legacy);
        } catch (Exception e) {
          log.error(e);
        }
      });
    } catch (Exception e) {
      log.error(e);
    }
  }

  private void initUpdater ()
  {
    try {
      EventQueue.invokeAndWait(() -> {
        try {
          Updater updater = _injector.getInstance(Updater.class);
          updater.init(this._args[1]);
        } catch (Exception e) {
          log.error(e);
        }
      });
    } catch (Exception e) {
      log.error(e);
    }
  }

  private void checkDirectories ()
  {
    // Stores all mods, and a config folder for each of them.
    FileUtil.createDir("mods");
    FileUtil.createDir("mods/config");

    // Stores clients for third-party servers.
    FileUtil.createDir("thirdparty");

    // Miscellaneous image assets for the launcher to use.
    FileUtil.createDir("KnightLauncher/images/");

    // External modules necessary for extra functionality (e.g., RPC)
    FileUtil.createDir("KnightLauncher/modules/");

    // Check if the deprecated "code-mods" folder exists, in that case, start migrating.
    if (FileUtil.fileExists("code-mods")) migrateLegacyCodeModsFolder();
  }

  private void migrateLegacyCodeModsFolder ()
  {
    File oldCodeModsFolder = new File("code-mods");
    File[] oldCodeModsFolderFiles = oldCodeModsFolder.listFiles();
    if (oldCodeModsFolderFiles == null) {
      oldCodeModsFolder.delete();
    } else {
      for (File file : oldCodeModsFolderFiles) {
        try {
          FileUtils.moveFile(file, new File(LauncherGlobals.USER_DIR + "/mods/" + file.getName()));
        } catch (IOException e) {
          log.error(e);
        }
      }
      oldCodeModsFolder.delete();
    }
  }

  // Checking if we're being run inside the game's directory, "getdown-pro.jar" should always be present if so.
  private void checkStartLocation ()
  {
    if (!FileUtil.fileExists("./getdown-pro.jar")) {
      String pathWarning = _localeManager.getValue("error.start_location");
      if (SystemUtil.isWindows()) {
        String steamGamePath = SteamUtil.getGamePathWindows();
        if (steamGamePath != null)
          pathWarning += _localeManager.getValue("error.start_location_steam_path", steamGamePath);
      }
      log.warning(pathWarning);
      Dialog.push(pathWarning, JOptionPane.WARNING_MESSAGE);
      //if (SystemUtil.isWindows()) DesktopUtil.openDir(SteamUtil.getGamePathWindows());
    }
  }

  /**
   * Updates the shortcut to the application if there is one and it points to an outdated Java runtime,
   * e.g. after a new launcher runtime got installed.
   */
  public void refreshShortcut ()
  {
    checkShortcut();
  }

  // Create a shortcut to the application if there's none, or update it if it points to an outdated Java runtime.
  private synchronized void checkShortcut ()
  {
    // Shortcuts point straight to a Java runtime and to this folder, see if they're still what the launcher uses.
    // Moving the launcher must rebuild the shortcut too, or it keeps opening nothing from the old folder, and the
    // version is in there so an update refreshes the shortcut's icon as well.
    // Only a hash is kept around so the username doesn't end up in the logs.
    String shortcutJava = String.valueOf((JavaUtil.getLauncherJavaExePath() + "|" + LauncherGlobals.USER_DIR + "|" + BuildConfig.getVersion()).hashCode());
    boolean shortcutJavaChanged = !shortcutJava.equals(_settingsManager.getValue("launcher.shortcutJava"));

    if (SystemUtil.isWindows() && FileUtil.fileExists(DesktopUtil.getPathToDesktop() + "/" + BuildConfig.getName()) && !shortcutJavaChanged) {
      return;
    }

    if (SystemUtil.isUnix() && FileUtil.fileExists(DesktopUtil.getPathToDesktop() + "/" + BuildConfig.getName() + ".desktop") && !shortcutJavaChanged) {
      return;
    }

    if (SystemUtil.isMac() && FileUtil.fileExists(System.getProperty("user.home") + "/Applications/Knight Launcher.app") && !shortcutJavaChanged) {
      return;
    }

    if (Settings.createShortcut) {
      BufferedImage bimg = ImageUtil.loadImageWithinJar("/rsrc/img/icon-512.png");
      try {
        if (SystemUtil.isWindows()) {
          ICOEncoder.write(bimg, new File(LauncherGlobals.USER_DIR + "/KnightLauncher/images/icon-512.ico"));
        } else if (SystemUtil.isUnix()) {
          File outputfile = new File(LauncherGlobals.USER_DIR + "/KnightLauncher/images/icon-512.png");
          ImageIO.write(bimg, "png", outputfile);
        } else if (SystemUtil.isMac()) {
          ZipUtil.extractFileWithinJar(
            "/rsrc/img/icon-512.icns",
            LauncherGlobals.USER_DIR + File.separator + "KnightLauncher" + File.separator + "images" + File.separator + "icon-512.icns"
          );
        }
      } catch (IOException e) {
        log.error(e);
      }

      if (SystemUtil.isWindows()) {
        makeShellLink();
      } else if (SystemUtil.isUnix()) {
        makeDesktopFile();
      } else if (SystemUtil.isMac()) {
        makeApplicationFile();
      }

      _settingsManager.setValue("launcher.shortcutJava", shortcutJava);
    }
  }

  private void makeShellLink ()
  {
    try {
      String name = getShortcutName();
      DesktopUtil.createShellLink(JavaUtil.getLauncherJavaExePath(),
        "-jar \"" + LauncherGlobals.USER_DIR + "\\KnightLauncher.jar\"",
        LauncherGlobals.USER_DIR,
        LauncherGlobals.USER_DIR + "\\KnightLauncher\\images\\icon-512.ico",
        "Start " + name,
        name
      );
    } catch (Exception e) {
      log.error("Failed to create shell link");
      log.error(e);
    }
  }

  private void makeDesktopFile ()
  {
    String name = getShortcutName();
    File desktopFile = new File(DesktopUtil.getPathToDesktop(), name + ".desktop");
    try {
      // Desktop entries are always UTF-8.
      Files.writeString(desktopFile.toPath(),
        "[Desktop Entry]\n" +
        "Version=1.5\n" +
        "Name=" + name + "\n" +
        "Comment=Open source game launcher for a certain game\n" +
        "Exec=\"" + JavaUtil.getLauncherJavaExePath() + "\" -jar KnightLauncher.jar\n" +
        "Icon=" + LauncherGlobals.USER_DIR + "/KnightLauncher/images/icon-512.png\n" +
        "Path=" + LauncherGlobals.USER_DIR + "/\n" +
        "Type=Application\n" +
        "Categories=Game;\n");
    } catch (IOException e) {
      log.error(e);
    }
  }

  private void makeApplicationFile ()
  {
    String appName = getShortcutName();
    String appExec = "launch";
    String bundleId = "com.lucasluqui.knightlauncher";

    Path applicationsDir = Paths.get(
      System.getProperty("user.home"),
      "Applications"
    );

    Path appBundle = applicationsDir.resolve(appName + ".app");
    Path contents = appBundle.resolve("Contents");
    Path macos = contents.resolve("MacOS");
    Path resources = contents.resolve("Resources");

    try {
      Files.createDirectories(macos);
      Files.createDirectories(resources);
    } catch (IOException e) {
      log.error(e);
    }

    Path launcher = macos.resolve(appExec);
    String launcherScript =
      "#!/bin/bash\n" +
      "cd \"" + LauncherGlobals.USER_DIR + "\"\n" +
      "\"" + JavaUtil.getLauncherJavaExePath() + "\" -jar KnightLauncher.jar\n";

    try {
      Files.writeString(launcher, launcherScript);
    } catch (IOException e) {
      log.error(e);
    }
    launcher.toFile().setExecutable(true);

    String plist =
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
      "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\"\n" +
      " \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n" +
      "<plist version=\"1.0\">\n" +
      "<dict>\n" +
      "    <key>CFBundleExecutable</key>\n" +
      "    <string>" + appExec + "</string>\n" +
      "    <key>CFBundleIdentifier</key>\n" +
      "    <string>" + bundleId + "</string>\n" +
      "    <key>CFBundleName</key>\n" +
      "    <string>" + appName + "</string>\n" +
      "    <key>CFBundlePackageType</key>\n" +
      "    <string>APPL</string>\n" +
      "    <key>CFBundleIconFile</key>\n" +
      "    <string>app</string>\n" +
      "    <key>CFBundleVersion</key>\n" +
      "    <string>1.0</string>\n" +
      "</dict>\n" +
      "</plist>\n";

    try {
      Files.writeString(contents.resolve("Info.plist"), plist);
    } catch (IOException e) {
      log.error(e);
    }

    try {
      Files.copy(
        Paths.get(LauncherGlobals.USER_DIR + "/KnightLauncher/images/icon-512.icns"),
        resources.resolve("app.icns"),
        StandardCopyOption.REPLACE_EXISTING
      );
    } catch (IOException e) {
      log.error(e);
    }
  }

  private String getShortcutName ()
  {
    return LauncherGlobals.USER_DIR.contains("Preview")
      ? BuildConfig.getName() + " (Preview)" : BuildConfig.getName();
  }

  private void setupHTTPSProtocol ()
  {
    System.setProperty("https.protocols", "TLSv1.2,TLSv1.3");
    System.setProperty("http.agent", "Mozilla/5.0");
    System.setProperty("https.agent", "Mozilla/5.0");
  }

  private void setupLogging ()
  {
    File logFile = new File(LauncherGlobals.USER_DIR + File.separator + "knightlauncher.log");
    File oldLogFile = new File(LauncherGlobals.USER_DIR + File.separator + "old-knightlauncher.log");

    // delete the current old log file if it exists.
    if (FileUtil.fileExists(oldLogFile.getAbsolutePath())) {
      FileUtil.deleteFile(oldLogFile.getAbsolutePath());
    }

    // rename the last log file to old.
    if (FileUtil.fileExists(logFile.getAbsolutePath())) {
      FileUtil.rename(logFile, oldLogFile);
    }

    if (DeployConfig.isDev()) {
      setupDebugLogging();
    }

    try {
      PrintStream printStream = new PrintStream(new BufferedOutputStream(Files.newOutputStream(logFile.toPath())), true);
      System.setOut(printStream);
      System.setErr(printStream);
    } catch (IOException e) {
      log.error(e);
    }
  }

  private void setupDebugLogging ()
  {
    Logger rootLogger = LogManager
      .getLogManager()
      .getLogger("");
    // Dev builds turn it on before settings are even loaded, then launcher.debug might ask for it again.
    if (rootLogger.getLevel() == Level.ALL) return;
    rootLogger.setLevel(Level.ALL);
    for (Handler handler : rootLogger.getHandlers()) {
      handler.setLevel(Level.ALL);
    }
    log.debug("Enabled debug logging");
  }

  private void logVMInfo ()
  {
    String systemUsername = System.getProperty("user.name");

    log.info("------------ VM Info ------------");
    log.info("OS Name: " + System.getProperty("os.name"));
    log.info("OS Arch: " + System.getProperty("os.arch"));
    log.info("OS Vers: " + System.getProperty("os.version"));
    log.info("Java Home: " + System.getProperty("java.home"));
    log.info("Java Vers: " + System.getProperty("java.version"));
    log.info("User Name Valid: " + TextUtil.isAlphanumeric(systemUsername));
    log.info("User Home: " + System.getProperty("user.home").replace(systemUsername, "USERNAME"));
    log.info("Current Directory: " + System.getProperty("user.dir").replace(systemUsername, "USERNAME"));
    log.info("---------------------------------");
  }

  private void logGameVMInfo ()
  {
    try {
      String systemUsername = System.getProperty("user.name");

      log.info("--------- Game VM Info ----------");
      log.info("Directory: " + JavaUtil.getGameJVMDirPath().replace(systemUsername, "USERNAME"));
      log.info("Executable: " + JavaUtil.getGameJVMExePath().replace(systemUsername, "USERNAME"));
      log.info("Data: " + JavaUtil.getGameJVMData());
      log.info("Version: " + JavaUtil.getJVMVersion(JavaUtil.getGameJVMExePath()));
      log.info("Arch: " + JavaUtil.getJVMArch(JavaUtil.getGameJVMExePath()));
      log.info("---------------------------------");
    } catch (Exception e) {
      log.error(e);
    }
  }

  private void logHostInfo ()
  {
    SystemInfo systemInfo = new SystemInfo();
    HardwareAbstractionLayer hardwareAbstractLayer = systemInfo.getHardware();

    log.info("----------- Host Info -----------");

    OperatingSystem os = systemInfo.getOperatingSystem();
    log.info("OS Version: " + os.getVersionInfo());

    CentralProcessor cpu = hardwareAbstractLayer.getProcessor();
    CentralProcessor.ProcessorIdentifier cpuProcId = cpu.getProcessorIdentifier();
    log.info("CPU: " + cpuProcId.getName());

    List<GraphicsCard> gpus = hardwareAbstractLayer.getGraphicsCards();
    for (int i = 0; i < gpus.size(); i++) {
      GraphicsCard gpu = gpus.get(i);
      log.info("GPU " + i + ": " + gpu.getVendor() + ", " + gpu.getName());
      log.info("GPU " + i + " Driver: " + gpu.getVersionInfo());
    }

    GlobalMemory memory = hardwareAbstractLayer.getMemory();
    log.info("Memory: " + FileUtils.byteCountToDisplaySize(memory.getTotal()));

    Baseboard baseboard = hardwareAbstractLayer.getComputerSystem().getBaseboard();
    log.info("Motherboard: " + baseboard.getManufacturer() + ", " + baseboard.getModel());
    log.info("Motherboard Version: " + baseboard.getVersion());

    List<Display> displays = hardwareAbstractLayer.getDisplays();
    for (int i = 0; i < displays.size(); i++) {
      Display display = displays.get(i);
      log.info("Display " + i + ": " + display.toString()
        .trim()
        .replace("\n", ", ")
        .replace("\r", "")
        .replaceAll(" +", " ")
      );
    }

    log.info("---------------------------------");
  }

  private boolean requiresJVMPatch ()
  {
    // First see if we're being forced to patch.
    if (this._args.length > 0 && this._args[0].equals("forceJVMPatch")) {
      return true;
    }

    // You need a 64-bit system to begin with.
    if (!SystemUtil.is64Bit()) return false;

    // Currently, Java VM patching is only supported on Windows systems and Linux installs through Steam.
    if (!SystemUtil.isWindows() && !(SystemUtil.isUnix() && Settings.PLATFORM_STEAM.equals(Settings.gamePlatform))) return false;

    // Check if there's already a 64-bit Java VM in the game's directory or if it already has been installed by the launcher.
    String javaVMVersion = JavaUtil.getGameJVMData();

    if ((JavaUtil.getJVMArch(JavaUtil.getGameJVMExePath()) == 64 && !javaVMVersion.contains("1.7")) || Settings.jvmPatched) {
      Settings.jvmPatched = true;
      _settingsManager.setValue("launcher.jvm_patched", "true");
      return false;
    }

    return true;
  }

  private boolean requiresUpdate ()
  {
    return this._args.length > 0 && this._args[0].equals("update");
  }

  private void loadOnline ()
  {
    ThreadingUtil.start("OnlineLoader", () -> {
      _flamingoManager.load();
      if (_flamingoManager.isOnline()) {
        for (BaseUI ui : getUIMap().values()) {
          ui.loadOnline();
        }
      }
    });
  }

  @SuppressWarnings("all")
  public void fetchGithubData ()
  {
    String rawResponseReleases = INetUtil.getWebpageContent(LauncherGlobals.GITHUB_API_RELEASES);

    if (rawResponseReleases == null) {
      log.error("Received no response from Github. Possible downtime?");
      finishUpdateCheck();
      return;
    }

    List<Release> releases = new ArrayList<>();
    try {
      JSONArray jsonReleases = new JSONArray(rawResponseReleases);
      for (int i = 0; i < jsonReleases.length() && releases.size() < MAX_RELEASES; i++) {
        JSONObject jsonRelease = jsonReleases.getJSONObject(i);
        if (jsonRelease.optBoolean("draft") || jsonRelease.optBoolean("prerelease")) continue;
        releases.add(new Release(
          jsonRelease.getString("tag_name"),
          jsonRelease.optString("published_at", ""),
          jsonRelease.optString("body", "")
        ));
      }
    } catch (Exception e) {
      log.error("Failed parsing releases from Github", e);
    }

    if (releases.isEmpty()) {
      log.error("Received no releases from Github");
      finishUpdateCheck();
      return;
    }

    this._releases = releases;
    this._latestRelease = releases.get(0).getTag();

    ThreadingUtil.executeWithDelay(this::maybeUpdate, 3000);
  }

  public void maybeUpdate ()
  {
    // Whatever happens below, unless we exit to update, the check is over by the time we return.
    try {
      checkForUpdate();
    } finally {
      finishUpdateCheck();
    }
  }

  private void checkForUpdate ()
  {
    LauncherUI launcherUI = this.getUI(LauncherUI.class);
    String currentVersion = BuildConfig.getVersion();

    if (!this._latestRelease.equalsIgnoreCase(currentVersion)) {

      // Special procedure for SNAPSHOT versions.
      // Also, avoid users in SNAPSHOT versions from staying behind.
      if (BuildConfig.isSnapshot()) {
        int currentVersionInt = Integer.parseInt(TextUtil.extractNumeric(currentVersion));
        int latestReleaseInt =  Integer.parseInt(TextUtil.extractNumeric(this._latestRelease));

        if (currentVersionInt < 1000) currentVersionInt *= 10;
        if (latestReleaseInt < 1000) latestReleaseInt *= 10;

        if (currentVersionInt <= latestReleaseInt) {
          log.info("Updating even though we're on a SNAPSHOT build",
            "currentVersionInt", currentVersionInt,
            "latestReleaseInt", latestReleaseInt
          );
          doUpdate(this._latestRelease);
        }

        return;
      }

      if (Settings.autoUpdate) {
        // Check if we're coming from a failed update
        // In that case do not autoupdate even if all other conditions matched.
        boolean updateFailed = this._args.length > 0 && this._args[0].equals("updateFailed");
        if (!updateFailed) {
          doUpdate(this._latestRelease);
        }
      }

      Settings.isOutdated = true;
      SwingUtilities.invokeLater(() -> launcherUI.updateButton.setVisible(true));
    }
  }

  /**
   * Marks the launcher update check as done, so anything waiting on it (like editors) can go ahead.
   */
  private void finishUpdateCheck ()
  {
    if (this._updateCheckFinished) return;
    this._updateCheckFinished = true;
    log.info("Launcher update check finished", "outdated", Settings.isOutdated);

    SwingUtilities.invokeLater(() -> {
      // Only refresh the editors if they were already built, there's no need to build them for this.
      EditorsUI editorsUI = (EditorsUI) _uiMap.get(EditorsUI.class);
      if (editorsUI != null) editorsUI.updateCheckFinished();
    });
  }

  /**
   * Whether the launcher already checked for updates this session, either successfully or not.
   */
  public boolean isUpdateCheckFinished ()
  {
    return this._updateCheckFinished;
  }

  public void doUpdate ()
  {
    doUpdate(this._latestRelease);
  }

  public void doUpdate (String newVersion)
  {
    try {
      Files.copy(Paths.get(LauncherGlobals.USER_DIR + "/KnightLauncher.jar"), Paths.get(LauncherGlobals.USER_DIR + "/updater.jar"), StandardCopyOption.REPLACE_EXISTING);

      // Sleep the thread for a bit to be fully sure updater.jar isn't locked.
      Thread.sleep(1000);

      ProcessUtil.run(JavaUtil.getLauncherCommandForJar(LauncherGlobals.USER_DIR + File.separator + "updater.jar", "update", newVersion), true);
      exit();
    } catch (Exception e) {
      String downloadErrMsg = "An error occurred while trying to start the launcher updater." +
        "\nPlease try again later.";
      downloadErrMsg += "\n\nError: " + e;
      for (StackTraceElement stElement : e.getStackTrace()) {
        downloadErrMsg += "\n" + stElement.toString();
      }

      List<File> files = new ArrayList<>();
      files.add(new File(LauncherGlobals.USER_DIR + File.separator + "knightlauncher.log"));
      files.add(new File(LauncherGlobals.USER_DIR + File.separator + "old-knightlauncher.log"));
      FileUtil.copyFilesToClipboard(files);
      downloadErrMsg += "\n\nRelevant log files were automatically copied to your clipboard.";

      Dialog.push(downloadErrMsg, JOptionPane.ERROR_MESSAGE);
      log.error(e);
    }
  }

  public void checkGetdown ()
  {
    try {
      BufferedReader br = new BufferedReader(new FileReader(LauncherGlobals.USER_DIR + File.separator + "getdown.txt"));
      String firstLine = br.readLine();
      br.close();

      if (firstLine.contains("Customized")) {
        log.info("Detected a legacy modified Getdown file. Resetting");
        resetGetdown();
      }
    } catch (IOException e) {
      log.error(e);
      resetGetdown();
    }
  }

  private void resetGetdown ()
  {
    log.info("Resetting Getdown...");
    URLDownloadQueue downloadQueue = null;
    try {
      downloadQueue = new URLDownloadQueue(
        "Getdown Reset",
        new URL("http://gamemedia2.spiralknights.com/spiral/" + _flamingoManager.getLocalGameVersion() + "/getdown.txt"),
        new File(LauncherGlobals.USER_DIR, "getdown.txt")
      );
    } catch (MalformedURLException e) {
      log.error(e);
    }

    _downloadManager.add(downloadQueue);
    _downloadManager.processQueues();
  }

  /**
   * Sometimes OS usernames that have cyrillic characters in them can make Java have a
   * bad time trying to read them for locating their TEMP path.
   * Let's give our friend a hand and store the temp files ourselves.
   */
  protected void checkTempDir ()
  {
    boolean containsCyrillic = System.getProperty("user.name").codePoints()
      .mapToObj(Character.UnicodeScript::of)
      .anyMatch(Character.UnicodeScript.CYRILLIC::equals);
    if (containsCyrillic) SystemUtil.fixTempDir(LauncherGlobals.USER_DIR + "/KnightLauncher/temp/");
  }

  public <T extends BaseUI> void registerUI (BaseUI ui)
  {
    _uiMap.put(ui.getClass(), ui);
    log.debug("Registered UI", "class", ui.getClass().getSimpleName());
  }

  public <T extends BaseUI> T getUI (Class<T> clazz)
  {
    BaseUI ui = _uiMap.get(clazz);

    // Not built yet during startup, see initSecondaryUIs. Only once the main window is up, so the
    // updater and the Java VM patcher, which don't use these, don't end up building them.
    if (ui == null && SECONDARY_UIS.contains(clazz) && _uiMap.containsKey(LauncherUI.class)) {
      ui = initUI(clazz);
    }

    if (ui == null) {
      log.error("Tried to get non-existent UI", "class", clazz.getSimpleName());
    }

    return clazz.cast(ui);
  }

  public Map<Class<? extends BaseUI>, BaseUI> getUIMap ()
  {
    return _uiMap;
  }

  public void disposeUI (Class<? extends BaseUI> clazz)
  {
    _uiMap.remove(clazz);
  }

  public void toggleElementsBlock (boolean block)
  {
    // Called from background tasks too (mod checks, mounting), but Swing must only be touched from the EDT.
    if (!SwingUtilities.isEventDispatchThread()) {
      SwingUtilities.invokeLater(() -> toggleElementsBlock(block));
      return;
    }

    for (BaseUI ui : _ctx.getApp().getUIMap().values()) {
      ui.toggleElementsBlock(block);
    }
  }

  public void selectedServerChanged ()
  {
    // Server list updates happen off the EDT (startup, refreshes), hop over so we don't race with Swing.
    if (!SwingUtilities.isEventDispatchThread()) {
      SwingUtilities.invokeLater(this::selectedServerChanged);
      return;
    }

    for (BaseUI ui : _ctx.getApp().getUIMap().values()) {
      ui.selectedServerChanged();
    }
  }

  public void showUI (Class<? extends BaseUI> clazz)
  {
    LauncherUI launcherUI = getUI(LauncherUI.class);
    BaseUI targetUI = getUI(clazz);

    for (BaseUI ui : _ctx.getApp().getUIMap().values()) {
      ui.getPanel().setVisible(false);
    }

    if (targetUI == null) {
      log.error("UI is null", "class", clazz.getSimpleName());
      return;
    }

    targetUI.getPanel().setBounds(Scale.rect(300, 75, 800, 550));

    launcherUI.guiFrame.add(targetUI.getPanel());
    targetUI.getPanel().setVisible(true);
    launcherUI.returnButton.setVisible(true);
  }

  public void returnToHome ()
  {
    for (BaseUI ui : _ctx.getApp().getUIMap().values()) {
      if (ui instanceof LauncherUI) {
        ui.getPanel().setVisible(true);
        ui.returnButton.setVisible(false);
      } else {
        ui.getPanel().setVisible(false);
        ui.returnButton.setVisible(false);
      }
    }
  }

  public String getLatestRelease ()
  {
    return this._latestRelease;
  }

  /**
   * Returns up to {@link #MAX_RELEASES} of the most recent releases, newest first. Empty if GitHub couldn't be reached.
   */
  public List<Release> getReleases ()
  {
    return this._releases;
  }

  /**
   * Starts a fresh launcher and exits this one. The new one waits for this one to let go of the instance lock.
   */
  public void restart ()
  {
    log.info("Restarting launcher");
    ProcessUtil.run(JavaUtil.getLauncherCommand(), true);
    exit();
  }

  public void exit ()
  {
    _discordPresenceClient.stop();
    try {
      getUI(LauncherUI.class).guiFrame.dispose();
    } catch (NullPointerException e) {
      log.error("Failed to dispose frame on exit");
    }
    System.exit(0);
  }

  public static class LauncherModule extends AbstractModule
  {
    @Override protected void configure ()
    {
      super.configure();
    }
  }

  @Inject protected LauncherContext _ctx;
  @Inject protected SettingsManager _settingsManager;
  @Inject protected LocaleManager _localeManager;
  @Inject protected ModManager _modManager;
  @Inject protected FlamingoManager _flamingoManager;
  @Inject protected DiscordPresenceClient _discordPresenceClient;
  @Inject protected ModuleManager _moduleManager;
  @Inject protected CacheManager _cacheManager;
  @Inject protected DownloadManager _downloadManager;
  @Inject protected KeyboardController _keyboardController;
  @Inject protected RuntimeManager _runtimeManager;


  protected String _latestRelease = null;

  protected volatile boolean _updateCheckFinished = false;

  protected List<Release> _releases = new ArrayList<>();

  /**
   * UIs built right after the main window is shown, rather than before.
   * See {@link #initSecondaryUI()}.
   */
  private static final List<Class<? extends BaseUI>> SECONDARY_UIS = List.of(
    SettingsUI.class,
    ModListUI.class,
    EditorsUI.class,
    ChangelogUI.class,
    PlayerCountUI.class
  );

  private final Map<Class<? extends BaseUI>, BaseUI> _uiMap = new ConcurrentHashMap<>();
  private final Set<Class<? extends BaseUI>> _uiBuilding = new HashSet<>();
  private final List<Class<? extends BaseUI>> _uiHistory = new ArrayList<>();

  // Held for as long as the launcher runs so no other instance can start.
  private FileLock _instanceLock;

  private final String[] _args;
  private final Injector _injector;

  private static final int MAX_RELEASES = 5;

  // How long to wait for a previous instance to exit when restarting.
  private static final int INSTANCE_LOCK_TIMEOUT = 5000;

  // For how long after showing up the main window gets put back up if it's minimized on its own.
  private static final long BOOT_KEEP_UP_DURATION = 10_000;
}
