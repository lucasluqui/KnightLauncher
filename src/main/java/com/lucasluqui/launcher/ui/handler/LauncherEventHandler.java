package com.lucasluqui.launcher.ui.handler;

import com.lucasluqui.swing.FontIcon;
import com.lucasluqui.swing.HiDpi;
import com.lucasluqui.swing.Scale;
import com.formdev.flatlaf.FlatClientProperties;
import com.google.inject.Inject;
import com.lucasluqui.dialog.Dialog;
import com.lucasluqui.discord.DiscordPresenceClient;
import com.lucasluqui.download.DownloadManager;
import com.lucasluqui.download.data.URLDownloadQueue;
import com.lucasluqui.launcher.*;
import com.lucasluqui.launcher.flamingo.FlamingoManager;
import com.lucasluqui.launcher.flamingo.data.Event;
import com.lucasluqui.launcher.flamingo.data.Server;
import com.lucasluqui.launcher.mod.ModManager;
import com.lucasluqui.launcher.setting.Settings;
import com.lucasluqui.launcher.setting.SettingsManager;
import com.lucasluqui.launcher.playercount.ui.PlayerCountUI;
import com.lucasluqui.launcher.ui.LauncherUI;
import com.lucasluqui.launcher.setting.ui.SettingsUI;
import com.lucasluqui.util.*;
import com.lucasluqui.swing.LoadingIcon;
import jiconfont.icons.font_awesome.FontAwesome;

import javax.swing.*;
import java.awt.*;
import java.awt.event.ActionListener;
import java.awt.event.MouseEvent;
import java.awt.event.MouseListener;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.lucasluqui.launcher.ui.Log.log;

public class LauncherEventHandler
{
  @Inject
  public LauncherEventHandler (LauncherContext ctx,
                               ModManager modManager,
                               SettingsManager settingsManager,
                               LocaleManager localeManager,
                               FlamingoManager flamingoManager,
                               CacheManager cacheManager,
                               DownloadManager downloadManager,
                               DiscordPresenceClient discordPresenceClient,
                               TrayManager trayManager)
  {
    this._ctx = ctx;
    this._modManager = modManager;
    this._settingsManager = settingsManager;
    this._localeManager = localeManager;
    this._flamingoManager = flamingoManager;
    this._cacheManager = cacheManager;
    this._downloadManager = downloadManager;
    this._discordPresenceClient = discordPresenceClient;
    this._trayManager = trayManager;
  }

  public void launchGameEvent (boolean altMode)
  {
    ThreadingUtil.start("GameLaunch", () -> {

      // block interactions with the launcher
      _ctx.getApp().toggleElementsBlock(true);

      // Take note of what's already running, so we only look for the processes we're about to start.
      final Map<Integer, String> existingProcesses = ProcessUtil.listJavaProcesses();
      final Set<Integer> existingGamePids = existingProcesses == null ? null
        : ProcessUtil.findProcesses(existingProcesses, LauncherGlobals.GAME_MAIN_CLASS, LauncherGlobals.ALT_MODE_ARG);

      // Only one regular game client at a time, any extra ones have to go through Alt Mode.
      // Alt Mode clients don't count towards it.
      if (!altMode && existingGamePids != null && !existingGamePids.isEmpty()) {
        log.debug("Game is already running, not launching another client", "pids", existingGamePids);
        Dialog.push(_localeManager.getValue("error.game_already_running_launch"), JOptionPane.WARNING_MESSAGE);
        _ctx.getApp().toggleElementsBlock(false);
        ui.resetLaunchButton();
        return;
      }

      Server selectedServer = _flamingoManager.getSelectedServer();
      String sanitizedServerName = selectedServer.getSanitizedName();

      // check if any game update took place since last launch.
      if (_modManager.gameVersionChanged()) {
        _modManager.checkInstalled();
        _modManager.mount();

        // re-lock server switching and launch button after mounting.
        this.updateServerSwitcher(true);
        this.ui.setLaunchEnabled(false);
      }

      if (selectedServer.isOfficial()) {
        // start: official servers launch procedure
        if (_modManager.getMountRequired()) {
          _modManager.mount();

          // re-lock server switching and launch button after mounting.
          this.updateServerSwitcher(true);
          this.ui.setLaunchEnabled(false);
        }

        _ctx.getApp().getUI(SettingsUI.class).eventHandler.saveAdditionalArgs();
        _ctx.getApp().getUI(SettingsUI.class).eventHandler.saveConnectionSettings();
        _settingsManager.applyGameSettings();

        // Remove any arguments in _JAVA_OPTIONS.
        JavaUtil.clearJavaOptions();

        if (Settings.loadCodeMods) {
          ProcessUtil.run(getCodeModsStartCommand(altMode), true);
        } else {
          if (Settings.PLATFORM_STEAM.equals(Settings.gamePlatform)) {
            // determine whether this is a preview install or not. if not, go for the live server appid.
            SteamUtil.runApp(selectedServer.isOfficialPreview() ? 99920 : 99900, SystemUtil.isMac());
          } else {
            if (SystemUtil.isWindows()) {
              ProcessUtil.run(LauncherGlobals.GETDOWN_ARGS_WIN, true);
            } else {
              ProcessUtil.run(LauncherGlobals.GETDOWN_ARGS, true);
            }
          }
        }

        if (Settings.useIngameRPC) ProcessUtil.run(RPC_COMMAND_LINE, true);
        // end: official servers launch procedure
      } else {
        // start: third party server launch procedure
        _ctx._progressBar.startTask();
        _ctx._progressBar.setBarMax(2);
        _ctx._progressBar.setState(_localeManager.getValue("m.launch_thirdparty_data", selectedServer.name));
        _ctx._progressBar.setBarValue(0);

        // we did not download this third party client yet, time to get it from the deployment url.
        if (!selectedServer.isInstalled()) {
          log.info("Downloading a third party client", "client", sanitizedServerName);

          _ctx._progressBar.setState(_localeManager.getValue("m.launch_thirdparty_download", selectedServer.name));
          _ctx._progressBar.setBarValue(1);

          File localFile = new File(_flamingoManager.getThirdPartyBaseDir() + sanitizedServerName + File.separator + "bundle.zip");

          try {
            _downloadManager.add(new URLDownloadQueue(
              sanitizedServerName,
              new URL(selectedServer.deployUrl + "/" + selectedServer.version + ".zip"),
              localFile
            ));
          } catch (MalformedURLException e) {
            log.error(e);
          }
          _downloadManager.processQueues();

          ZipUtil.unzip(localFile.getAbsolutePath(),
            _flamingoManager.getThirdPartyBaseDir() + sanitizedServerName);

          FileUtil.deleteFile(localFile.getAbsolutePath());
        }

        // let's see if we need to update the third party client
        if (selectedServer.isOutdated()) {
          log.info("Updating third party client", "client", selectedServer.name);

          _ctx._progressBar.setState(_localeManager.getValue("m.launch_thirdparty_update", selectedServer.name));
          _ctx._progressBar.setBarValue(1);

          File localFile = new File(_flamingoManager.getThirdPartyBaseDir() + sanitizedServerName + File.separator + "bundle.zip");

          try {
            _downloadManager.add(new URLDownloadQueue(
              sanitizedServerName + " Update",
              new URL(selectedServer.deployUrl + "/" + selectedServer.version + ".zip"),
              localFile
            ));
          } catch (MalformedURLException e) {
            log.error(e);
          }
          _downloadManager.processQueues();

          ZipUtil.unzip(localFile.getAbsolutePath(),
            _flamingoManager.getThirdPartyBaseDir() + sanitizedServerName);

          FileUtil.deleteFile(localFile.getAbsolutePath());

          // Delete the old base.zip bundle so we have an up-to-date vanilla state zip.
          if (FileUtil.fileExists(selectedServer.getRootDirectory() + "/rsrc/base.zip")) {
            FileUtil.deleteFile(selectedServer.getRootDirectory() + "/rsrc/base.zip");
            try {
              _ctx._progressBar.setState(_localeManager.getValue("m.launch_thirdparty_bundle_regen", selectedServer.name));
              ZipUtil.zipFolderContents(new File(selectedServer.getRootDirectory() + "/rsrc"),
                new File(selectedServer.getRootDirectory() + "/rsrc/base.zip"), "base.zip");
            } catch (Exception e) {
              log.error(e);
            }
          }
        }
        log.debug("Third party client up to date", "client", selectedServer.name);

        // make sure there's a base zip file we can use to clean files with.
        String rootDir = selectedServer.getRootDirectory();
        if (FileUtil.fileExists(rootDir + "/rsrc")
          && !FileUtil.fileExists(rootDir + "/rsrc/base.zip")) {
          try {
            ZipUtil.zipFolderContents(new File(rootDir + "/rsrc"), new File(rootDir + "/rsrc/base.zip"), "base.zip");
          } catch (Exception e) {
            log.error(e);
          }
        }

        // we already have the client files,
        // the client is up to date, or the download has finished.
        // and so we start it up!
        _ctx._progressBar.setBarValue(2);

        ProcessUtil.runFromDirectory(getThirdPartyClientStartCommand(selectedServer, altMode),
          _flamingoManager.getThirdPartyBaseDir() + sanitizedServerName,
          true);

        _ctx._progressBar.finishTask();
      }

      log.info("Starting game", "server", selectedServer.name, "platform", Settings.gamePlatform, "code", Settings.loadCodeMods);
      _ctx._progressBar.setState(_localeManager.getValue("m.game_launching"));
      ui.launchButton.setIcon(new LoadingIcon());
      ui.launchButton.setText(_localeManager.getValue("m.launching"));
      checkGameLaunch(existingProcesses);
    });

  }

  public void launchGameAltEvent ()
  {
    ThreadingUtil.start("GameLaunchAlt", () -> {

      if (_flamingoManager.getSelectedServer().isOfficial()) {
        // official servers alt launch procedure
        ProcessUtil.run(LauncherGlobals.ALT_CLIENT_ARGS, true);
        _discordPresenceClient.stop();
      } else {
        // third party alt launch procedure
      }

    });

  }

  public void repairGameFilesEvent ()
  {
    ThreadingUtil.start("GameRepair", () -> {
      _modManager.setMountRequired(true);
      _modManager.startStrictFileRebuild();
      _modManager.mount();
    });
  }

  public void gameSettingsEvent ()
  {
    _ctx.getApp().getUI(SettingsUI.class).tabbedPane.setSelectedIndex(1);
    _ctx.getApp().showUI(SettingsUI.class);
  }

  public void openGameFolderEvent ()
  {
    _ctx.getApp().getUI(SettingsUI.class).eventHandler.openRootFolderEvent(null);
  }

  public void displaySelectedServerInfo ()
  {
    Server selectedServer = _flamingoManager.getSelectedServer();

    String infoString = _localeManager.getValue(
      "m.server_info_text",
      new String[]{
        selectedServer.name,
        selectedServer.description,
        selectedServer.version,
        selectedServer.managedBy
      }
    );

    if (!selectedServer.siteUrl.equalsIgnoreCase("null"))
      infoString += _localeManager.getValue("m.server_info_text_siteurl", selectedServer.siteUrl);

    if (!selectedServer.communityUrl.equalsIgnoreCase("null"))
      infoString += _localeManager.getValue("m.server_info_text_communityurl", selectedServer.communityUrl);

    if (!selectedServer.sourceCodeUrl.equalsIgnoreCase("null"))
      infoString += _localeManager.getValue("m.server_info_text_sourcecode", selectedServer.sourceCodeUrl);

    infoString += _localeManager.getValue("m.server_info_text_disclaimer");

    Dialog.push(
      infoString,
      selectedServer.name + " " + _localeManager.getValue("t.server_info"),
      JOptionPane.INFORMATION_MESSAGE
    );
  }

  /**
   * Shows the official server's player count on the side pane, if there's one to show yet.
   */
  private void showOfficialPlayerCount (Server official)
  {
    if (!_flamingoManager.isOnline()) return;

    ui.officialPlayerCountLabel.setText(official.playerCount < 0 ? "???" : String.valueOf(official.playerCount));
    ui.officialPlayerCountLabel.setIcon(PlayerCountUI.trendIcon(official.playerCountTrend, 13));
    ui.officialPlayerCountLabel.setToolTipText(PlayerCountUI.trendText(_localeManager, official.playerCountTrend));
    ui.setOfficialPlayerCountLoading(false);
  }

  /**
   * Starts refreshing the official server's player count periodically, if it isn't already.
   */
  private void startOfficialPlayerCountRefresh ()
  {
    if (_playerCountRefresh != null) return;
    long interval = _ctx.getApp().getUI(PlayerCountUI.class).eventHandler.getRefreshInterval();
    _playerCountRefresh = _scheduler.scheduleWithFixedDelay(this::refreshOfficialPlayerCount,
      interval, interval, TimeUnit.MILLISECONDS);
  }

  private void refreshOfficialPlayerCount ()
  {
    // Nobody's looking while we're hidden away in the tray, skip it until we're back.
    if (_hidden) return;

    Server official = _flamingoManager.findServerByName("Official");
    if (official == null) return;

    // Back to the loading animation while we fetch the new count.
    SwingUtilities.invokeLater(() -> {
      if (_flamingoManager.getSelectedServer() == official) {
        ui.setOfficialPlayerCountLoading(true);
      }
    });

    _flamingoManager.fetchOfficialPlayerCount(official);
    log.debug("Refreshed player count", "count", official.playerCount);

    SwingUtilities.invokeLater(() -> {
      if (_flamingoManager.getSelectedServer() == official) showOfficialPlayerCount(official);

      // Keep the history in step with the count, if it's open.
      PlayerCountUI playerCountUI = _ctx.getApp().getUI(PlayerCountUI.class);
      if (playerCountUI.isShowing()) playerCountUI.eventHandler.refreshHistory();
    });
  }

  public void selectedServerChanged ()
  {
    Server selectedServer = _flamingoManager.getSelectedServer();

    if (selectedServer != null) {
      if (selectedServer.isOfficial()) {
        ui.setLaunchEnabled(selectedServer.enabled == 1);
        ui.selectedServerLabel.setText("Official");
        ui.playerCountTitleLabel.setVisible(false);
        ui.playerCountLabel.setVisible(false);
        ui.officialPlayerCountButton.setVisible(true);
        showOfficialPlayerCount(selectedServer);
        startOfficialPlayerCountRefresh();
        ui.serverInfoButton.setEnabled(false);
        ui.serverInfoButton.setVisible(false);
      } else {
        ui.setLaunchEnabled(selectedServer.enabled == 1);

        ui.selectedServerLabel.setText("");

        ui.serverInfoButton.setEnabled(true);
        ui.serverInfoButton.setVisible(true);
        ui.serverInfoButton.setText(selectedServer.name);

        // TODO: Fetch player count.
        ui.playerCountTitleLabel.setVisible(true);
        ui.playerCountLabel.setVisible(true);
        ui.officialPlayerCountButton.setVisible(false);
      }

      if (selectedServer.events != null || selectedServer.defaultEvent != null) {
        updateBanner();
      }

      for (ActionListener al : ui.serverNoticeButton.getActionListeners()) {
        ui.serverNoticeButton.removeActionListener(al);
      }

      if (selectedServer.notice != null && !selectedServer.notice.equalsIgnoreCase("null")) {
        String noticeTitle =
            selectedServer.noticeTitle.equalsIgnoreCase("null") ?
              _localeManager.getValue("b.server_notice") : selectedServer.noticeTitle;

        ui.serverNoticeButton.setText(noticeTitle);
        ui.serverNoticeButton.setToolTipText(noticeTitle);

        ui.serverNoticeButton.addActionListener(
          _ -> Dialog.push(selectedServer.notice, noticeTitle, JOptionPane.WARNING_MESSAGE)
        );

        ui.serverNoticeButton.setVisible(true);
      } else {
        ui.serverNoticeButton.setVisible(false);
      }

      // The event cards stack on top of the server notice when there's one.
      SwingUtilities.invokeLater(ui::layoutEventCards);

      ui.resetLaunchButton();

      updateServerSwitcher(false);
    } else {
      // fallback to official in rare error scenario
      _flamingoManager.setSelectedServer(_flamingoManager.findServerByName("Official"));
    }
  }

  public void updateServerSwitcher (boolean locked)
  {
    // Rebuilding the switcher calls updateUI(), which blows up if it races with the EDT.
    if (!SwingUtilities.isEventDispatchThread()) {
      SwingUtilities.invokeLater(() -> updateServerSwitcher(locked));
      return;
    }

    this.ui.serverSwitcherPane.removeAll();

    List<Server> serverList = _flamingoManager.getServerList();
    if (!serverList.isEmpty()) {
      int count = 0;
      String borderColor = ColorUtil.colorToHexString(locked ? CustomColors.INTERFACE_SERVERSWITCHER_HOVER_BORDER_LOCKED : CustomColors.INTERFACE_SERVERSWITCHER_HOVER_BORDER);

      ImageIcon officialServerImageIcon = createServerIcon(ImageUtil.loadImageWithinJar("/rsrc/img/server-official.png"));
      ImageIcon defaultServerImageIcon = createServerIcon(ImageUtil.loadImageWithinJar("/rsrc/img/icon-default.png"));

      for (Server server : serverList) {
        JPanel serverIconPane = new JPanel();
        serverIconPane.setLayout(null);
        serverIconPane.setBackground(CustomColors.INTERFACE_MAINPANE_BACKGROUND);
        serverIconPane.setBounds(Scale.rect(0, count * 50, 50, 50));

        JLabel serverIcon = new JLabel();
        serverIcon.setBounds(Scale.rect(4, 4, 42, 42));
        serverIcon.setHorizontalAlignment(SwingConstants.CENTER);
        if (server.isOfficial()) {
          serverIcon.setIcon(officialServerImageIcon);
        } else {
          ImageIcon serverIconImageIcon;
          if (server.serverIcon.equalsIgnoreCase("null")) {
            serverIconImageIcon = defaultServerImageIcon;
          } else {
            int size = HiDpi.px(Scale.px(32));
            BufferedImage serverIconBufferedImage = _cacheManager.fetchImage(server.serverIcon, size, size);
            serverIconImageIcon = serverIconBufferedImage != null
              ? createServerIcon(serverIconBufferedImage)
              : defaultServerImageIcon;
          }
          serverIcon.setIcon(server.serverIcon.equalsIgnoreCase("null") ? defaultServerImageIcon : serverIconImageIcon);
        }
        serverIcon.setToolTipText(server.name);
        serverIconPane.add(serverIcon);

        if (server == _flamingoManager.getSelectedServer()) {
          serverIcon.putClientProperty(FlatClientProperties.STYLE, "arc: 15; border:2,8,2,8," + borderColor + ",2; background:" + ColorUtil.colorToHexString(CustomColors.INTERFACE_MAINPANE_BACKGROUND));
          serverIcon.updateUI();
        } else {
          serverIcon.addMouseListener(new MouseListener()
          {
            @Override
            public void mouseClicked (MouseEvent e)
            {
              if (!locked) {
                _flamingoManager.setSelectedServer(server);
              }
            }

            @Override
            public void mousePressed (MouseEvent e)
            {
            }

            @Override
            public void mouseReleased (MouseEvent e)
            {
            }

            @Override
            public void mouseEntered (MouseEvent e)
            {
              if (!locked) {
                serverIcon.putClientProperty(FlatClientProperties.STYLE, "arc: 15; border:2,8,2,8," + borderColor + ",2; background:" + ColorUtil.colorToHexString(CustomColors.INTERFACE_MAINPANE_BACKGROUND));
                serverIcon.updateUI();
              }
            }

            @Override
            public void mouseExited (MouseEvent e)
            {
              if (!locked) {
                serverIcon.putClientProperty(FlatClientProperties.STYLE, "arc: 0; border:0,0,0,0");
                serverIcon.updateUI();
              }
            }
          });
        }

        this.ui.serverSwitcherPane.add(serverIconPane);
        count++;
      }

      JPanel addServerPane = new JPanel();
      addServerPane.setLayout(null);
      addServerPane.setBackground(CustomColors.INTERFACE_MAINPANE_BACKGROUND);
      addServerPane.setBounds(Scale.rect(0, count * 50, 50, 50));

      JLabel addServerIcon = new JLabel();
      addServerIcon.setBounds(Scale.rect(4, 4, 42, 42));
      addServerIcon.setHorizontalAlignment(SwingConstants.CENTER);
      addServerIcon.setToolTipText(_localeManager.getValue("m.add_server"));
      addServerIcon.setIcon(FontIcon.of(FontAwesome.PLUS, Scale.px(18), Color.WHITE));
      addServerIcon.setVisible(false);
      addServerPane.add(addServerIcon);
      addServerIcon.addMouseListener(new MouseListener()
      {
        @Override
        public void mouseClicked (MouseEvent e)
        {
          Dialog.push(_localeManager.getValue("m.add_server_text"), _localeManager.getValue("m.add_server"), JOptionPane.INFORMATION_MESSAGE);
        }

        @Override
        public void mousePressed (MouseEvent e)
        {
        }

        @Override
        public void mouseReleased (MouseEvent e)
        {
        }

        @Override
        public void mouseEntered (MouseEvent e)
        {
          addServerIcon.putClientProperty(FlatClientProperties.STYLE, "arc: 15; border:2,8,2,8," + ColorUtil.colorToHexString(CustomColors.INTERFACE_SERVERSWITCHER_HOVER_BORDER) + ",2");
          addServerIcon.updateUI();
        }

        @Override
        public void mouseExited (MouseEvent e)
        {
          addServerIcon.putClientProperty(FlatClientProperties.STYLE, "arc: 0; border:0,0,0,0");
          addServerIcon.updateUI();
        }
      });

      this.ui.serverSwitcherPane.add(addServerPane);

      this.ui.serverSwitcherPane.setPreferredSize(Scale.dim(50, count * 50));

      this.ui.serverSwitcherPaneScrollBar.setBounds(
        this.ui.serverSwitcherPaneScrollBar.getX(),
        this.ui.serverSwitcherPaneScrollBar.getY(),
        this.ui.serverSwitcherPaneScrollBar.getWidth(),
        Scale.px(550)
      );

      this.ui.serverSwitcherPane.setLayout(null);

      this.ui.serverSwitcherPane.updateUI();
      this.ui.serverSwitcherPaneScrollBar.updateUI();
    }
  }

  public void updateBanner ()
  {
    // All banner state is owned by the EDT, the rotation timer and the navigation controls live there too.
    if (!SwingUtilities.isEventDispatchThread()) {
      SwingUtilities.invokeLater(this::updateBanner);
      return;
    }

    _bannerCycleTimer.stop();
    _bannerGeneration.incrementAndGet();

    List<Event> events = new ArrayList<>();
    Server selectedServer = _flamingoManager.getSelectedServer();
    if (_flamingoManager.isOnline() && selectedServer != null) {
      long now = System.currentTimeMillis();
      if (selectedServer.events != null) {
        for (Event event : selectedServer.events) {
          // Leave out events that have already ended, upcoming ones are fine.
          if (event.endsAt == 0L || event.endsAt > now) events.add(event);
        }
      }

      // The default event is only shown when there's nothing else to display.
      if (events.isEmpty() && selectedServer.defaultEvent != null) {
        events.add(selectedServer.defaultEvent);
      }
    }

    _bannerEvents = events;

    // Drop cached images that no longer belong to any event in rotation.
    Set<String> banners = new HashSet<>();
    for (Event event : events) banners.add(event.banner);
    _bannerImageCache.keySet().retainAll(banners);

    List<String> titles = new ArrayList<>();
    List<String> badges = new ArrayList<>();
    for (Event event : events) {
      titles.add(event.content.split("\\|")[0]);
      if (event.isStartingLater()) {
        badges.add(_localeManager.getValue("m.event_starting_soon"));
      } else if (event.isEndingSoon()) {
        badges.add(_localeManager.getValue("m.event_ending_soon"));
      } else {
        badges.add(null);
      }
    }
    this.ui.setEventCards(titles, badges);

    if (events.isEmpty()) return;

    showBannerEvent(new Random().nextInt(events.size()));

    // Fill in the cards' backgrounds after the banner being shown, which takes priority.
    if (events.size() > 1) {
      for (int i = 0; i < events.size(); i++) {
        final int index = i;
        final Event event = events.get(i);
        _bannerExecutor.execute(() -> {
          // The events might have changed by the time we get to this one.
          if (_bannerEvents != events) return;
          LauncherUI.BannerImage image = loadBannerImage(event);
          if (image == null) return;
          SwingUtilities.invokeLater(() -> {
            if (_bannerEvents == events) this.ui.setEventCardImage(index, image.frames.get(0));
          });
        });
      }
    }
  }

  public void nextBannerEvent ()
  {
    if (_bannerEvents.isEmpty()) return;
    showBannerEvent((_bannerIndex + 1) % _bannerEvents.size());
  }

  public void selectBannerEvent (int index)
  {
    if (index < 0 || index >= _bannerEvents.size() || index == _bannerIndex) return;
    showBannerEvent(index);
  }

  private void showBannerEvent (int index)
  {
    final List<Event> events = _bannerEvents;
    final Event event = events.get(index);
    final int generation = _bannerGeneration.incrementAndGet();

    _bannerIndex = index;

    // Restarting here also resets the countdown when the user navigates manually.
    if (events.size() > 1) {
      _bannerCycleTimer.restart();
    } else {
      _bannerCycleTimer.stop();
    }
    this.ui.setActiveEventCard(index, events.size() > 1 ? BANNER_CYCLE_INTERVAL : 0);

    _bannerExecutor.execute(() -> {
      // The user might have already moved on to another banner.
      if (_bannerGeneration.get() != generation) return;

      LauncherUI.BannerImage image = loadBannerImage(event);
      SwingUtilities.invokeLater(() -> {
        if (_bannerGeneration.get() != generation) return;
        applyBannerEvent(event, image, generation);
      });

      // Have the next banner ready by the time we rotate to it.
      if (events.size() > 1) loadBannerImage(events.get((index + 1) % events.size()));
    });
  }

  /**
   * A server icon for the server switcher, rounded off and made at the display's resolution.
   */
  private static ImageIcon createServerIcon (BufferedImage image)
  {
    double scale = HiDpi.scale();
    int size = Scale.px(32);
    BufferedImage resized = ImageUtil.resizeImagePreserveTransparency(image, HiDpi.px(size, scale), HiDpi.px(size, scale));
    Image rounded = ImageUtil.addRoundedCorners(resized, HiDpi.px(Scale.px(15), scale));
    return HiDpi.icon(ImageUtil.toBufferedImage(rounded), size, size);
  }

  private LauncherUI.BannerImage loadBannerImage (Event event)
  {
    LauncherUI.BannerImage image = _bannerImageCache.get(event.banner);
    if (image != null) return image;

    try {
      String bannerImage = event.banner.split("\\|")[0];
      double bannerIntensity = Double.parseDouble(event.banner.split("\\|")[1]);
      if (!bannerImage.contains(".gif")) {
        image = new LauncherUI.BannerImage(this.ui.processImageForBanner(_cacheManager.fetchImage(bannerImage, HiDpi.px(Scale.px(800)), HiDpi.px(Scale.px(550))), bannerIntensity));
      } else {
        image = this.ui.processAnimatedImageForBanner(ImageUtil.getAnimatedImageFromURL(bannerImage), bannerIntensity);
      }
    } catch (Exception e) {
      log.error("Failed to load banner image", "banner", event.banner, e);
      return null;
    }

    if (image != null) _bannerImageCache.put(event.banner, image);
    return image;
  }

  private void applyBannerEvent (Event event, LauncherUI.BannerImage image, int generation)
  {
    this.ui.fadeToBanner(image != null ? image.frames.get(0) : null);

    if (image != null) {
      this.ui.playAnimatedBannersButton.setVisible(image.isAnimated());
      if (image.isAnimated()) {
        this.ui.playAnimatedBanner(image, () -> _bannerGeneration.get() == generation);
      }
    } else {
      this.ui.playAnimatedBannersButton.setVisible(false);
    }

    this.ui.bannerLoading.setVisible(false);
    this.ui.panel.repaint();

    this.ui.bannerTitle.setText(event.content.split("\\|")[0]);
    this.ui.bannerTitle.setVisible(true);

    String bannerSubtitle = event.content.split("\\|")[1];

    if (bannerSubtitle.contains("\n")) {
      this.ui.bannerSubtitle1.setText(bannerSubtitle.split("\n")[0]);
      this.ui.bannerSubtitle2.setText(bannerSubtitle.split("\n")[1]);
      this.ui.bannerSubtitle2.setVisible(true);
    } else {
      this.ui.bannerSubtitle1.setText(bannerSubtitle);
      this.ui.bannerSubtitle2.setVisible(false);
    }
    this.ui.bannerSubtitle1.setVisible(true);

    if (event.link != null) {
      ActionListener[] listeners = this.ui.bannerLinkButton.getActionListeners();
      for (ActionListener listener : listeners) {
        this.ui.bannerLinkButton.removeActionListener(listener);
      }

      this.ui.bannerLinkButton.addActionListener(l -> {
        DesktopUtil.openWebpage(event.link);
      });
      this.ui.bannerLinkButton.setVisible(true);
    } else {
      this.ui.bannerLinkButton.setVisible(false);
    }

    if (event.endsAt != 0L || event.startsAt != 0L) {

      if (event.startsAt > System.currentTimeMillis()) {
        // The event has not yet started
        this.ui.bannerTimer.setText(_localeManager.getValue("m.banner_starts_at_time_remaining", localizeTimeRemaining(DateUtil.getFormattedTimeRemaining(event.startsAt))));
        this.ui.bannerTimer.setToolTipText(_localeManager.getValue("m.banner_starts_at_time", DateUtil.getFormattedTime(event.startsAt)));
      } else if (System.currentTimeMillis() > event.endsAt) {
        // The event already ended
        this.ui.bannerTimer.setText(_localeManager.getValue("m.banner_ends_at_ended"));
        this.ui.bannerTimer.setToolTipText(null);
      } else {
        // The event is currently running
        this.ui.bannerTimer.setText(_localeManager.getValue("m.banner_ends_at_time_remaining", localizeTimeRemaining(DateUtil.getFormattedTimeRemaining(event.endsAt))));
        this.ui.bannerTimer.setToolTipText(_localeManager.getValue("m.banner_ends_at_time", DateUtil.getFormattedTime(event.endsAt)));
      }

      // In any case, the timer needs to be visible
      this.ui.setBannerTimerEndingSoon(event.isEndingSoon());
      this.ui.bannerTimer.setVisible(true);
    } else {
      // Nothing to show here.
      this.ui.bannerTimer.setVisible(false);
    }
  }

  public void switchBannerAnimations ()
  {
    Settings.playAnimatedBanners = !Settings.playAnimatedBanners;
    _settingsManager.setValue("launcher.playAnimatedBanners", Boolean.toString(Settings.playAnimatedBanners));

    Icon playAnimatedBannersIconEnabled = FontIcon.of(FontAwesome.EYE, Scale.px(18), Color.WHITE);
    Icon playAnimatedBannersIconDisabled = FontIcon.of(FontAwesome.EYE_SLASH, Scale.px(18), Color.WHITE);
    this.ui.playAnimatedBannersButton.setIcon(Settings.playAnimatedBanners ? playAnimatedBannersIconEnabled : playAnimatedBannersIconDisabled);
    this.ui.playAnimatedBannersButton.setToolTipText(_localeManager.getValue(Settings.playAnimatedBanners ? "m.animated_banners_disable" : "m.animated_banners_enable"));
    this.ui.playAnimatedBannersButton.setBackground(Settings.playAnimatedBanners ? CustomColors.INTERFACE_BUTTON_BACKGROUND : CustomColors.LIGHT_RED);
  }

  private String[] getCodeModsStartCommand (boolean altMode)
  {
    List<String> argsList = new ArrayList<>();

    if (SystemUtil.isWindows()) {
      argsList.add(LauncherGlobals.USER_DIR + File.separator + "java_vm" + File.separator + "bin" + File.separator + "java");
      argsList.add("-classpath");
      argsList.add(LauncherGlobals.USER_DIR + File.separator + "./code/config.jar;" +
        LauncherGlobals.USER_DIR + File.separator + "./code/projectx-config.jar;" +
        LauncherGlobals.USER_DIR + File.separator + "./code/projectx-pcode.jar;" +
        LauncherGlobals.USER_DIR + File.separator + "./code/lwjgl.jar;" +
        LauncherGlobals.USER_DIR + File.separator + "./code/lwjgl_util.jar;" +
        LauncherGlobals.USER_DIR + File.separator + "./code/jinput.jar;" +
        LauncherGlobals.USER_DIR + File.separator + "./code/jutils.jar;" +
        LauncherGlobals.USER_DIR + File.separator + "./code/jshortcut.jar;" +
        LauncherGlobals.USER_DIR + File.separator + "./code/commons-beanutils.jar;" +
        LauncherGlobals.USER_DIR + File.separator + "./code/commons-digester.jar;" +
        LauncherGlobals.USER_DIR + File.separator + "./code/commons-logging.jar;" +
        LauncherGlobals.USER_DIR + File.separator + "./code/discord-game-sdk4j.jar;" +
        LauncherGlobals.USER_DIR + File.separator + "./code/gson.jar;" +
        LauncherGlobals.USER_DIR + File.separator + "KnightLauncher.jar;");
      argsList.add("-Dcom.threerings.getdown=false");
      if (Settings.gameDisableExplicitGC) argsList.add("-XX:+DisableExplicitGC");
      if (Settings.gameUseCustomGC) argsList.add("-XX:+Use" + Settings.gameGarbageCollector + "GC");
      argsList.add(altMode ? "-Xms512M" : "-Xms" + Settings.gameMemory + "M");
      argsList.add(altMode ? "-Xmx512M" : "-Xmx" + Settings.gameMemory + "M");
      if (altMode) argsList.add(LauncherGlobals.ALT_MODE_ARG);
      argsList.add("-XX:SoftRefLRUPolicyMSPerMB=10");

      if (!Settings.gameAdditionalArgs.isEmpty()) {
        argsList.addAll(Arrays.asList(Settings.gameAdditionalArgs.trim().split("\n")));
      }

      argsList.add("-Djava.library.path=" + LauncherGlobals.USER_DIR + File.separator + "./native");
      argsList.add("-Dorg.lwjgl.util.NoChecks=true");
      argsList.add("-Dsun.java2d.d3d=false");
      argsList.add("-Dappdir=" + LauncherGlobals.USER_DIR + File.separator + ".");
      argsList.add("-Dresource_dir=" + LauncherGlobals.USER_DIR + File.separator + "./rsrc");
      argsList.add("com.lucasluqui.bootstrap.Bootstrap");
    } else {
      argsList.add(LauncherGlobals.USER_DIR + File.separator + "java" + File.separator + "bin" + File.separator + "java");
      argsList.add("-classpath");
      argsList.add(LauncherGlobals.USER_DIR + File.separator + "code/config.jar:" +
        LauncherGlobals.USER_DIR + File.separator + "code/projectx-config.jar:" +
        LauncherGlobals.USER_DIR + File.separator + "code/projectx-pcode.jar:" +
        LauncherGlobals.USER_DIR + File.separator + "KnightLauncher.jar:" +
        LauncherGlobals.USER_DIR + File.separator + "code/lwjgl.jar:" +
        LauncherGlobals.USER_DIR + File.separator + "code/lwjgl_util.jar:" +
        LauncherGlobals.USER_DIR + File.separator + "code/jinput.jar:" +
        LauncherGlobals.USER_DIR + File.separator + "code/jshortcut.jar:" +
        LauncherGlobals.USER_DIR + File.separator + "code/commons-beanutils.jar:" +
        LauncherGlobals.USER_DIR + File.separator + "code/commons-digester.jar:" +
        LauncherGlobals.USER_DIR + File.separator + "code/commons-logging.jar:" +
        LauncherGlobals.USER_DIR + File.separator + "./code/discord-game-sdk4j.jar;" +
        LauncherGlobals.USER_DIR + File.separator + "./code/gson.jar;");
      argsList.add("-Dcom.threerings.getdown=false");
      if (Settings.gameDisableExplicitGC) argsList.add("-XX:+DisableExplicitGC");
      if (Settings.gameUseCustomGC) argsList.add("-XX:+Use" + Settings.gameGarbageCollector + "GC");
      argsList.add(altMode ? "-Xms512M" : "-Xms" + Settings.gameMemory + "M");
      argsList.add(altMode ? "-Xmx512M" : "-Xmx" + Settings.gameMemory + "M");
      if (altMode) argsList.add(LauncherGlobals.ALT_MODE_ARG);
      argsList.add("-XX:SoftRefLRUPolicyMSPerMB=10");

      if (!Settings.gameAdditionalArgs.isEmpty()) {
        argsList.addAll(Arrays.asList(Settings.gameAdditionalArgs.trim().split("\n")));
      }

      argsList.add("-Djava.library.path=" + LauncherGlobals.USER_DIR + File.separator + "native");
      argsList.add("-Dorg.lwjgl.util.NoChecks=true");
      argsList.add("-Dsun.java2d.d3d=false");
      argsList.add("-Dappdir=" + LauncherGlobals.USER_DIR + File.separator);
      argsList.add("-Dresource_dir=" + LauncherGlobals.USER_DIR + File.separator + "rsrc");
      argsList.add("com.lucasluqui.bootstrap.Bootstrap");
    }

    return argsList.toArray(new String[argsList.size()]);
  }

  private String[] getThirdPartyClientStartCommand (Server server, boolean altMode)
  {
    List<String> argsList = new ArrayList<>();
    String sanitizedServerName = server.getSanitizedName();
    String thirdPartyBaseDir = _flamingoManager.getThirdPartyBaseDir();

    if (SystemUtil.isWindows()) {
      argsList.add(thirdPartyBaseDir + sanitizedServerName + File.separator + "java_vm" + File.separator + "bin" + File.separator + "java");
      argsList.add("-classpath");
      argsList.add(
        thirdPartyBaseDir + sanitizedServerName + File.separator + "./code/config.jar;" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "./code/projectx-config.jar;" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "./code/projectx-pcode.jar;" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "./code/lwjgl.jar;" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "./code/lwjgl_util.jar;" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "./code/jinput.jar;" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "./code/jshortcut.jar;" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "./code/commons-beanutils.jar;" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "./code/commons-digester.jar;" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "./code/commons-logging.jar;"
      );
      argsList.add("-Dcom.threerings.getdown=false");
      if (Settings.gameDisableExplicitGC) argsList.add("-XX:+DisableExplicitGC");
      if (Settings.gameUseCustomGC) {
        if (Settings.gameGarbageCollector.equalsIgnoreCase("ZGC")) {
          // do nothing.
        } else {
          if (Settings.gameGarbageCollector.equalsIgnoreCase("Parallel")) {
            argsList.add("-XX:+UseParallelOldGC");
          }
          argsList.add("-XX:+Use" + Settings.gameGarbageCollector + "GC");
        }
      }
      argsList.add(altMode ? "-Xms512M" : "-Xms" + Settings.gameMemory + "M");
      argsList.add(altMode ? "-Xmx512M" : "-Xmx" + Settings.gameMemory + "M");
      if (altMode) argsList.add(LauncherGlobals.ALT_MODE_ARG);
      argsList.add("-XX:+AggressiveOpts");
      argsList.add("-XX:SoftRefLRUPolicyMSPerMB=10");

      if (!Settings.gameAdditionalArgs.isEmpty()) {
        argsList.addAll(Arrays.asList(Settings.gameAdditionalArgs.trim().split("\n")));
      }

      argsList.add("-Djava.library.path=" + thirdPartyBaseDir + sanitizedServerName + File.separator + "./native");
      argsList.add("-Dorg.lwjgl.util.NoChecks=true");
      argsList.add("-Dsun.java2d.d3d=false");
      argsList.add("-Dappdir=" + thirdPartyBaseDir + sanitizedServerName + File.separator + ".");
      argsList.add("-Dresource_dir=" + thirdPartyBaseDir + sanitizedServerName + File.separator + "./rsrc");
      argsList.add("com.threerings.projectx.client.ProjectXApp");
    } else {
      argsList.add(thirdPartyBaseDir + sanitizedServerName + File.separator + "java" + File.separator + "bin" + File.separator + "java");
      argsList.add("-classpath");
      argsList.add(
        thirdPartyBaseDir + sanitizedServerName + File.separator + "code/config.jar:" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "code/projectx-config.jar:" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "code/projectx-pcode.jar:" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "code/lwjgl.jar:" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "code/lwjgl_util.jar:" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "code/jinput.jar:" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "code/jshortcut.jar:" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "code/commons-beanutils.jar:" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "code/commons-digester.jar:" +
        thirdPartyBaseDir + sanitizedServerName + File.separator + "code/commons-logging.jar:"
      );
      argsList.add("-Dcom.threerings.getdown=false");
      if (Settings.gameDisableExplicitGC) argsList.add("-XX:+DisableExplicitGC");
      if (Settings.gameUseCustomGC) {
        if (Settings.gameGarbageCollector.equalsIgnoreCase("ZGC")) {
          // do nothing.
        } else {
          if (Settings.gameGarbageCollector.equalsIgnoreCase("Parallel")) {
            argsList.add("-XX:+UseParallelOldGC");
          }
          argsList.add("-XX:+Use" + Settings.gameGarbageCollector + "GC");
        }
      }
      argsList.add(altMode ? "-Xms512M" : "-Xms" + Settings.gameMemory + "M");
      argsList.add(altMode ? "-Xmx512M" : "-Xmx" + Settings.gameMemory + "M");
      if (altMode) argsList.add(LauncherGlobals.ALT_MODE_ARG);
      argsList.add("-XX:+AggressiveOpts");
      argsList.add("-XX:SoftRefLRUPolicyMSPerMB=10");

      if (!Settings.gameAdditionalArgs.isEmpty()) {
        argsList.addAll(Arrays.asList(Settings.gameAdditionalArgs.trim().split("\n")));
      }

      argsList.add("-Djava.library.path=" + thirdPartyBaseDir + sanitizedServerName + File.separator + "native");
      argsList.add("-Dorg.lwjgl.util.NoChecks=true");
      argsList.add("-Dsun.java2d.d3d=false");
      argsList.add("-Dappdir=" + thirdPartyBaseDir + sanitizedServerName + File.separator);
      argsList.add("-Dresource_dir=" + thirdPartyBaseDir + sanitizedServerName + File.separator + "rsrc");
      argsList.add("com.threerings.projectx.client.ProjectXApp");
    }

    return argsList.toArray(new String[argsList.size()]);
  }

  /**
   * Waits for the game client to show up, then starts a game session, which also hides the launcher
   * to the tray if the user wants so.
   *
   * @param existingProcesses Java processes that were already running before launching, or null if unknown.
   */
  private void checkGameLaunch (Map<Integer, String> existingProcesses)
  {
    Set<Integer> gamePids = new HashSet<>();
    boolean regularClientLaunched = false;
    boolean detectionFailed = existingProcesses == null;
    boolean getdownSeen = false;

    long deadline = System.currentTimeMillis() + GAME_LAUNCH_TIMEOUT;
    while (!detectionFailed && System.currentTimeMillis() < deadline) {
      Map<Integer, String> processes = ProcessUtil.listJavaProcesses();
      if (processes == null) {
        detectionFailed = true;
        break;
      }

      // Leave out anything that was already running before launching.
      processes.keySet().removeAll(existingProcesses.keySet());

      Set<Integer> found = ProcessUtil.findProcesses(processes, LauncherGlobals.GAME_MAIN_CLASS);
      if (!found.isEmpty()) {
        gamePids = found;
        regularClientLaunched = !ProcessUtil.findProcesses(processes, LauncherGlobals.GAME_MAIN_CLASS, LauncherGlobals.ALT_MODE_ARG).isEmpty();
        break;
      }

      // Getdown comes up before the game does (also when launching through Steam), and it might take a while
      // updating or waiting on the user. The game can't show up until it's done, so keep waiting while it's open.
      if (!ProcessUtil.findProcesses(processes, GETDOWN_COMMAND_LINE).isEmpty()) {
        if (!getdownSeen) {
          log.debug("Getdown is running, waiting for it to start the game");

          // Getdown has its own window, so we can get out of the way already.
          if (Settings.hideWhileGameRunning) SwingUtilities.invokeLater(this::hideLauncher);
        }
        getdownSeen = true;
        deadline = System.currentTimeMillis() + GAME_LAUNCH_TIMEOUT;
      }

      try {
        Thread.sleep(GAME_LAUNCH_POLL_INTERVAL);
      } catch (InterruptedException e) {
        log.error(e);
        break;
      }
    }

    // We might have hidden away when getdown showed up, come back if the game isn't there to start a session.
    if (getdownSeen && gamePids.isEmpty()) {
      try {
        SwingUtilities.invokeAndWait(this::restoreLauncher);
      } catch (Exception e) {
        log.error(e);
      }
    }

    if (detectionFailed) {
      // We can't tell whether the game launched, so we stay as we are, as we wouldn't know when it closes either.
      log.warning("Could not check whether the game launched");
    } else if (gamePids.isEmpty()) {
      Dialog.push(_localeManager.getValue("error.game_launch"), _localeManager.getValue("t.game_launch_error"), JOptionPane.ERROR_MESSAGE);
    } else {
      log.info("Game launched", "pids", gamePids, "regular", regularClientLaunched);
      SwingUtilities.invokeLater(this::enterGameSession);

      // Only one regular client at a time, so the next regular launch has to wait until this one closes.
      if (regularClientLaunched) blockLaunchUntilGameCloses();
    }

    // unblock launcher interactions
    _ctx.getApp().toggleElementsBlock(false);

    ui.resetLaunchButton();
  }

  /**
   * Stops Discord presence while the game is running and, if the user wants so, hides the launcher to the tray.
   * Everything goes back to normal once every game client has closed.
   */
  private void enterGameSession ()
  {
    _discordPresenceClient.stop();
    if (Settings.hideWhileGameRunning) hideLauncher();

    // A session might already be going on if another client was launched in the meantime.
    if (_gameWatcher == null) {
      _gameWatcher = _scheduler.scheduleWithFixedDelay(this::checkGameClosed,
        GAME_WATCH_INTERVAL, GAME_WATCH_INTERVAL, TimeUnit.MILLISECONDS);
    }
  }

  private void checkGameClosed ()
  {
    // Look for any game client rather than just the one we launched, so Alt Mode clients keep the session going too.
    Set<Integer> gamePids = ProcessUtil.findJavaProcesses(LauncherGlobals.GAME_MAIN_CLASS);

    // Can't tell right now, try again next time.
    if (gamePids == null || !gamePids.isEmpty()) return;

    log.info("Game closed");
    _gameWatcher.cancel(false);
    _gameWatcher = null;
    SwingUtilities.invokeLater(this::exitGameSession);
  }

  /**
   * Keeps regular launches off while a regular game client is running, as only one regular client goes
   * at a time. Alt Mode stays available. Lifts once every regular game client has closed.
   */
  public void blockLaunchUntilGameCloses ()
  {
    if (_blockWatcher != null) return;
    log.debug("Blocking regular launches until the running game closes");

    _blockedByGame = true;
    SwingUtilities.invokeLater(ui::updateLaunchButtonEnabled);

    _blockWatcher = _scheduler.scheduleWithFixedDelay(this::checkBlockingGameClosed,
      GAME_WATCH_INTERVAL, GAME_WATCH_INTERVAL, TimeUnit.MILLISECONDS);
  }

  /**
   * Whether regular launches are off because a regular game client is running.
   */
  public boolean isLaunchBlockedByGame ()
  {
    return _blockedByGame;
  }

  private void checkBlockingGameClosed ()
  {
    // Only regular clients count, Alt Mode ones don't get in the way of a regular launch.
    Set<Integer> gamePids = ProcessUtil.findJavaProcesses(LauncherGlobals.GAME_MAIN_CLASS, LauncherGlobals.ALT_MODE_ARG);

    // Can't tell right now, try again next time.
    if (gamePids == null || !gamePids.isEmpty()) return;

    log.debug("Regular game client closed, regular launches are allowed again");
    _blockWatcher.cancel(false);
    _blockWatcher = null;
    _blockedByGame = false;
    SwingUtilities.invokeLater(ui::updateLaunchButtonEnabled);
  }

  private void exitGameSession ()
  {
    // An editor might still be running, it'll bring us back once it closes.
    if (_editorSessions == 0) restoreLauncher();
    _discordPresenceClient.resume();
    _discordPresenceClient.setDetails(_localeManager.getValue("presence.ready"));
  }

  /**
   * Hides the launcher to the tray as soon as a freshly launched editor shows up, if the user wants so.
   * Everything goes back to normal once every editor and game client has closed.
   *
   * @param process The editor's process.
   */
  public void enterEditorSession (Process process)
  {
    if (process == null || !process.isAlive()) return;

    // Nobody reads the editor's output, so keep it from piling up. It'd freeze once the pipe fills up.
    ProcessUtil.discardOutput(process);

    if (!Settings.hideWhileEditorRunning) return;

    _editorSessions++;

    ThreadingUtil.startDaemon("EditorWatcher", () -> watchEditor(process.toHandle()));
  }

  /**
   * Same as {@link #enterEditorSession(Process)}, for editors started through getdown. Getdown goes away once
   * it has started the editor, so it's the editor's own process that has to be followed.
   *
   * @param getdown The getdown process.
   * @param editorClass The main class of the editor getdown is starting.
   */
  public void enterGetdownEditorSession (Process getdown, String editorClass)
  {
    if (getdown == null) return;

    // Nobody reads getdown's output, so keep it from piling up.
    ProcessUtil.discardOutput(getdown);

    if (!Settings.hideWhileEditorRunning) return;

    _editorSessions++;

    long startedAt = System.currentTimeMillis();
    ThreadingUtil.startDaemon("EditorWatcher", () -> {
      ProcessHandle editor = null;
      try {
        editor = waitForGetdownEditor(getdown, editorClass, startedAt);
      } catch (InterruptedException e) {
        log.error(e);
      }
      watchEditor(editor);
    });
  }

  /**
   * Waits for getdown to start an editor. It might have to update the game first, so there's only a
   * time limit once getdown itself is gone.
   *
   * @return The editor's process, or null if it never showed up.
   */
  private ProcessHandle waitForGetdownEditor (Process getdown, String editorClass, long startedAt) throws InterruptedException
  {
    long deadline = Long.MAX_VALUE;
    while (System.currentTimeMillis() < deadline) {
      if (deadline == Long.MAX_VALUE && !getdown.isAlive()) deadline = System.currentTimeMillis() + EDITOR_WINDOW_TIMEOUT;

      Set<Integer> pids = ProcessUtil.findJavaProcesses(editorClass);
      if (pids != null) {
        for (int pid : pids) {
          ProcessHandle editor = ProcessHandle.of(pid).orElse(null);
          // Leave out any editors that were already running.
          if (editor != null && editor.info().startInstant().map(i -> i.toEpochMilli() >= startedAt).orElse(true)) return editor;
        }
      }
      Thread.sleep(GETDOWN_EDITOR_POLL_INTERVAL);
    }
    log.warning("Editor never showed up", "class", editorClass);
    return null;
  }

  /**
   * Hides the launcher once the editor shows up and follows it until it closes.
   */
  private void watchEditor (ProcessHandle editor)
  {
    try {
      if (editor != null) {
        waitForEditorWindow(editor);
        if (editor.isAlive()) SwingUtilities.invokeLater(this::hideLauncher);
        editor.onExit().join();
      }
    } catch (InterruptedException e) {
      log.error(e);
    }
    SwingUtilities.invokeLater(this::exitEditorSession);
  }

  /**
   * Waits until the editor has a window up, it closes, or we give up on it. Returns right away if there's
   * no telling when its window shows up.
   */
  private void waitForEditorWindow (ProcessHandle process) throws InterruptedException
  {
    long pid = process.pid();
    long deadline = System.currentTimeMillis() + EDITOR_WINDOW_TIMEOUT;
    while (process.isAlive() && System.currentTimeMillis() < deadline) {
      Boolean hasWindow = ProcessUtil.hasVisibleWindow(pid);
      if (hasWindow == null || hasWindow) return;
      Thread.sleep(EDITOR_WINDOW_POLL_INTERVAL);
    }
  }

  private void exitEditorSession ()
  {
    log.debug("Editor closed");
    _editorSessions--;

    // A game client might still be running, it'll bring us back once it closes.
    if (_editorSessions == 0 && _gameWatcher == null) restoreLauncher();
  }

  private void hideLauncher ()
  {
    if (_hidden) return;
    _hidden = true;

    if (_trayManager.show(this::restoreLauncher, () -> _ctx.getApp().exit())) {
      ui.guiFrame.setVisible(false);
    } else {
      // No system tray to go to, just minimize instead.
      if (!_deiconifyListenerAdded) {
        ui.guiFrame.addWindowListener(new WindowAdapter()
        {
          @Override
          public void windowDeiconified (WindowEvent e)
          {
            restoreLauncher();
          }
        });
        _deiconifyListenerAdded = true;
      }
      ui.minimize();
    }

    pauseBanner();
  }

  /**
   * Brings the launcher back up if it's hidden away while the game or an editor runs. Safe to call from any thread.
   *
   * @return Whether it was hidden away and is now coming back up.
   */
  public boolean popBackUp ()
  {
    if (!_hidden) return false;
    EventQueue.invokeLater(this::restoreLauncher);
    return true;
  }

  private void restoreLauncher ()
  {
    if (!_hidden) return;
    _hidden = false;

    _trayManager.hide();
    ui.guiFrame.setVisible(true);
    ui.guiFrame.setState(Frame.NORMAL);
    ui.guiFrame.toFront();
    ui.guiFrame.requestFocus();

    updateBanner();

    // Refreshes were skipped while hidden, so the count we have might be outdated.
    if (_playerCountRefresh != null) _scheduler.execute(this::refreshOfficialPlayerCount);
  }

  /**
   * Stops the banner rotation and animations and drops the cached banner images.
   * Showing the banner again is a matter of calling {@link #updateBanner()}.
   */
  private void pauseBanner ()
  {
    _bannerCycleTimer.stop();

    // Stops any animated banner and makes pending loads bail out.
    _bannerGeneration.incrementAndGet();
    _bannerImageCache.clear();

    // The cards hold on to their banner images too, they get rebuilt along with the banner.
    _bannerEvents = new ArrayList<>();
    this.ui.setEventCards(new ArrayList<>(), new ArrayList<>());

    // We just let go of the banner images which can take quite a bit of memory, give it back while the game runs.
    System.gc();
  }

  private String localizeTimeRemaining (String remainingString)
  {
    if (remainingString.isEmpty()) return _localeManager.getValue("m.less_than_minute");
    return remainingString.replace("{d}", _localeManager.getValue("m.days"))
      .replace("{h}", _localeManager.getValue("m.hours"))
      .replace("{m}", _localeManager.getValue("m.minutes"));
  }

  @Inject private LauncherUI ui;

  protected LauncherContext _ctx;
  protected ModManager _modManager;
  protected SettingsManager _settingsManager;
  protected LocaleManager _localeManager;
  protected FlamingoManager _flamingoManager;
  protected CacheManager _cacheManager;
  protected DownloadManager _downloadManager;
  protected DiscordPresenceClient _discordPresenceClient;
  protected TrayManager _trayManager;

  public String _currentWarning = "";
  public String _latestRelease = "";

  private final Timer _bannerCycleTimer = new Timer(BANNER_CYCLE_INTERVAL, e -> nextBannerEvent());

  // Bumped every time a different banner is shown, so stale loads and animations know to bail out.
  private final AtomicInteger _bannerGeneration = new AtomicInteger();

  private final ExecutorService _bannerExecutor = Executors.newSingleThreadExecutor(r -> {
    Thread thread = new Thread(r, "BannerLoader");
    thread.setDaemon(true);
    return thread;
  });

  // Processed banner images, keyed by the event's banner string.
  private final Map<String, LauncherUI.BannerImage> _bannerImageCache = new ConcurrentHashMap<>();

  private List<Event> _bannerEvents = new ArrayList<>();
  private int _bannerIndex = 0;

  // Runs the periodic background checks: the game watcher and the player count refresh.
  private final ScheduledExecutorService _scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
    Thread thread = new Thread(r, "LauncherScheduler");
    thread.setDaemon(true);
    return thread;
  });

  private volatile ScheduledFuture<?> _gameWatcher;
  private ScheduledFuture<?> _playerCountRefresh;

  // Watches the running regular game client, regular launches are off until it closes.
  private volatile ScheduledFuture<?> _blockWatcher;
  private volatile boolean _blockedByGame = false;

  // Whether the launcher is currently hidden in tray.
  private volatile boolean _hidden = false;

  // Editors we're hidden away for, only touched from the event dispatch thread.
  private int _editorSessions = 0;

  private boolean _deiconifyListenerAdded = false;

  // How often to look for a launched editor's window, and how long to wait for it before hiding anyway.
  private static final int EDITOR_WINDOW_POLL_INTERVAL = 250;
  private static final int EDITOR_WINDOW_TIMEOUT = 30000;

  // How often to look for an editor getdown is starting. Listing processes is costly, so not too often.
  private static final int GETDOWN_EDITOR_POLL_INTERVAL = 1000;

  // How often to look for the game client after launching, and how long to wait for it before giving up.
  // The wait starts over for as long as getdown is open.
  private static final int GAME_LAUNCH_POLL_INTERVAL = 1000;
  private static final int GAME_LAUNCH_TIMEOUT = 20000;

  // How getdown shows up in its command line, both when we start it and when Steam does.
  private static final String GETDOWN_COMMAND_LINE = "getdown";

  // How often to check whether the game client is still running while the launcher is hidden.
  private static final int GAME_WATCH_INTERVAL = 3000;

  // How long each event stays on screen before rotating to the next one.
  private static final int BANNER_CYCLE_INTERVAL = 8000;

  private final String[] RPC_COMMAND_LINE = new String[]{".\\KnightLauncher\\modules\\skdiscordrpc\\SK-DiscordRPC.exe", BuildConfig.getVersion()};
}
