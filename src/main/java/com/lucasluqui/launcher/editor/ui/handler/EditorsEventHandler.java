package com.lucasluqui.launcher.editor.ui.handler;

import com.google.inject.Inject;
import com.lucasluqui.dialog.Dialog;
import com.lucasluqui.util.BuildConfig;
import com.lucasluqui.launcher.LauncherContext;
import com.lucasluqui.launcher.LauncherGlobals;
import com.lucasluqui.launcher.LocaleManager;
import com.lucasluqui.launcher.ModuleManager;
import com.lucasluqui.launcher.editor.data.Editor;
import com.lucasluqui.launcher.flamingo.FlamingoManager;
import com.lucasluqui.launcher.flamingo.data.Server;
import com.lucasluqui.launcher.setting.Settings;
import com.lucasluqui.launcher.editor.ui.EditorsUI;
import com.lucasluqui.launcher.ui.LauncherUI;
import com.lucasluqui.util.JavaUtil;
import com.lucasluqui.util.ProcessUtil;
import com.lucasluqui.util.SystemUtil;
import com.lucasluqui.util.ThreadingUtil;

import javax.swing.*;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static com.lucasluqui.launcher.editor.ui.Log.log;

public class EditorsEventHandler
{
  @Inject
  public EditorsEventHandler (LocaleManager localeManager,
                              FlamingoManager flamingoManager,
                              ModuleManager moduleManager)
  {
    this._localeManager = localeManager;
    this._flamingoManager = flamingoManager;
    this._moduleManager = moduleManager;
  }

  public void startEditor (Editor editor)
  {
    // With auto-update on, the launcher may be about to restart into a new version, wait for it to settle.
    if (isAwaitingUpdateCheck()) {
      Dialog.push(_localeManager.getValue("m.editor_checking_updates_warning"), _localeManager.getValue("t.warning"), JOptionPane.WARNING_MESSAGE);
      return;
    }

    // With auto-update off, editors might not match an outdated launcher.
    // Let the user know before going ahead.
    if (!Settings.autoUpdate && Settings.isOutdated) {
      boolean confirm = Dialog.pushWithConfirm(
        _localeManager.getValue("m.editor_outdated_launcher_warning",
          new String[]{ _ctx.getApp().getLatestRelease(), BuildConfig.getVersion() }),
        _localeManager.getValue("t.warning"), JOptionPane.WARNING_MESSAGE);
      if (!confirm) return;
    }

    this.ui.editorLaunchFakeProgressBar.setMaximum(editor.stallTime);

    if (_flamingoManager.getSelectedServer().isOfficial()) {
      // Any attempts to start the legacy Scene Editor must first show a warning.
      if (editor.name.equalsIgnoreCase("editor_scene_legacy")) {
        boolean confirm = Dialog.pushWithConfirm(_localeManager.getValue("m.scene_editor_legacy_warning"), _localeManager.getValue("t.warning"), JOptionPane.WARNING_MESSAGE);
        if (confirm) {
          checkDiscordClips();
          startEditor(editor.className, editor.arg, false);
        }
        return;
      }

      // Similar case for the Crucible Editor.
      if (editor.name.equalsIgnoreCase("editor_crucible")) {
        boolean confirm = Dialog.pushWithConfirm(_localeManager.getValue("m.crucible_editor_warning"), _localeManager.getValue("t.warning"), JOptionPane.WARNING_MESSAGE);
        if (confirm) {
          checkDiscordClips();
          startCrucibleEditor();
        }
        return;
      }

      // Not any of them, move on.
      checkDiscordClips();
      startEditor(editor.className, editor.arg, false);
    } else {
      // Check if this editor is supported by third parties first.
      if (editor.classNameThirdParty == null) {
        Dialog.push(_localeManager.getValue("error.not_supported"), _localeManager.getValue("t.error"), JOptionPane.ERROR_MESSAGE);
        return;
      }

      // All clear, move on.
      checkDiscordClips();
      startEditor(editor.classNameThirdParty, editor.arg, true);
    }
  }

  /**
   * Lets the user know that Discord Clips can make editors lag, if it is running.
   */
  private void checkDiscordClips ()
  {
    if (!ProcessUtil.isRunning(DISCORD_CLIPS_PROCESS)) return;
    Dialog.push(_localeManager.getValue("m.editor_discord_clips_warning"), _localeManager.getValue("t.warning"), JOptionPane.WARNING_MESSAGE);
  }

  /**
   * Starts one of the listed editors by its name.
   */
  public void startEditor (String name)
  {
    for (Editor editor : editors) {
      if (editor.name.equals(name)) {
        startEditor(editor);
        return;
      }
    }
    log.warning("Editor not found", "name", name);
  }

  @SuppressWarnings("all")
  private void startEditor (String editorClassName, String arg, boolean thirdparty)
  {
    if (!spiralviewExtracted) {
      _moduleManager.loadSpiralview();
      spiralviewExtracted = true;
    }

    if (!isBooting) {
      isBooting = true;
      ThreadingUtil.start("EditorBoot", this::startedBooting);

      String libSeparator = JavaUtil.getJavaVMCommandLineSeparator();
      String classpath = "";
      String rootDir = _flamingoManager.getSelectedServer().getRootDirectory();
      if (!thirdparty)
        classpath += rootDir + File.separator + "./KnightLauncher/modules/spiralview/spiralview.jar" + libSeparator;
      if (thirdparty) classpath += LauncherGlobals.USER_DIR + File.separator + "./KnightLauncher.jar" + libSeparator;
      classpath += rootDir + File.separator + "./code/projectx-config.jar" + libSeparator;
      classpath += rootDir + File.separator + "./code/projectx-pcode.jar" + libSeparator;
      classpath += rootDir + File.separator + "./code/lwjgl.jar" + libSeparator;
      classpath += rootDir + File.separator + "./code/lwjgl-opengl.jar" + libSeparator;
      classpath += rootDir + File.separator + "./code/lwjgl-openal.jar" + libSeparator;
      classpath += rootDir + File.separator + "./code/lwjgl-glfw.jar" + libSeparator;
      classpath += rootDir + File.separator + "./code/lwjgl-jawt.jar" + libSeparator;
      classpath += rootDir + File.separator + "./code/lwjgl3-awt.jar" + libSeparator;

      if (SystemUtil.isWindows()) {
        classpath += rootDir + File.separator + "./code/lwjgl-natives-windows.jar" + libSeparator;
        classpath += rootDir + File.separator + "./code/lwjgl-opengl-natives-windows.jar" + libSeparator;
        classpath += rootDir + File.separator + "./code/lwjgl-openal-natives-windows.jar" + libSeparator;
        classpath += rootDir + File.separator + "./code/lwjgl-glfw-natives-windows.jar" + libSeparator;
      }

      if (SystemUtil.isMac()) {
        if (SystemUtil.isARM()) {
          classpath += rootDir + File.separator + "./code/lwjgl-natives-macos-arm64.jar" + libSeparator;
          classpath += rootDir + File.separator + "./code/lwjgl-opengl-natives-macos-arm64.jar" + libSeparator;
          classpath += rootDir + File.separator + "./code/lwjgl-openal-natives-macos-arm64.jar" + libSeparator;
          classpath += rootDir + File.separator + "./code/lwjgl-glfw-natives-macos-arm64.jar" + libSeparator;
        } else {
          classpath += rootDir + File.separator + "./code/lwjgl-natives-macos.jar" + libSeparator;
          classpath += rootDir + File.separator + "./code/lwjgl-opengl-natives-macos.jar" + libSeparator;
          classpath += rootDir + File.separator + "./code/lwjgl-openal-natives-macos.jar" + libSeparator;
          classpath += rootDir + File.separator + "./code/lwjgl-glfw-natives-macos.jar" + libSeparator;
        }
      }

      if (SystemUtil.isUnix()) {
        classpath += rootDir + File.separator + "./code/lwjgl-natives-linux.jar" + libSeparator;
        classpath += rootDir + File.separator + "./code/lwjgl-opengl-natives-linux.jar" + libSeparator;
        classpath += rootDir + File.separator + "./code/lwjgl-openal-natives-linux.jar" + libSeparator;
        classpath += rootDir + File.separator + "./code/lwjgl-glfw-natives-linux.jar" + libSeparator;
      }

      // Just in case?
      classpath += rootDir + File.separator + "./code/jshortcut.jar" + libSeparator;
      classpath += rootDir + File.separator + "./code/commons-beanutils.jar" + libSeparator;
      classpath += rootDir + File.separator + "./code/commons-digester.jar" + libSeparator;
      classpath += rootDir + File.separator + "./code/commons-logging.jar";


      List<String> editorCmdLine = new ArrayList<>();
      editorCmdLine.add(JavaUtil.getGameJVMExePath());
      editorCmdLine.add("-classpath");
      editorCmdLine.add(classpath);
      editorCmdLine.add("-Xms2G");
      editorCmdLine.add("-Xmx2G");
      editorCmdLine.add("-Dcom.threerings.getdown=false");
      editorCmdLine.add("-Dorg.lwjgl.util.NoChecks=true");
      editorCmdLine.add("-Dsun.java2d.d3d=false");
      editorCmdLine.add("-XX:-CreateCoredumpOnCrash");
      editorCmdLine.add("-XX:+SuppressFatalErrorMessage");
      editorCmdLine.add("--add-opens=java.base/java.lang=ALL-UNNAMED");
      editorCmdLine.add("--add-opens=java.base/java.util=ALL-UNNAMED");
      editorCmdLine.add("--enable-native-access=ALL-UNNAMED");
      if (SystemUtil.isUnix()) {
        // LWJGL picks EGL on Wayland sessions, but AWT still runs on XWayland and AWTGLCanvas needs GLX
        editorCmdLine.add("-Dorg.lwjgl.opengl.contextAPI=native");
      }
      if (thirdparty) {
        editorCmdLine.add("-XX:SoftRefLRUPolicyMSPerMB=10");
      }
      editorCmdLine.add("-Dappdir=" + rootDir + File.separator + "./");
      editorCmdLine.add("-Dresource_dir=" + rootDir + File.separator + "./rsrc");
      editorCmdLine.add("-Djava.library.path=" + rootDir + File.separator + "./native");
      editorCmdLine.add(editorClassName);
      editorCmdLine.add(arg);

      Process process = ProcessUtil.runFromDirectory(editorCmdLine.toArray(new String[editorCmdLine.size()]), rootDir, true);
      initEditorTask(process);
    }
  }

  /**
   * Starts the Crucible Editor with the exact same command the game uses: through getdown, which puts together
   * the editor's command line itself from getdown.txt and extra.txt.
   */
  private void startCrucibleEditor ()
  {
    if (!isBooting) {
      isBooting = true;
      ThreadingUtil.start("EditorBoot", this::startedBooting);

      String rootDir = LauncherGlobals.USER_DIR;
      String[] command = {
        JavaUtil.getGameJVMExePath(),
        "-jar",
        rootDir + File.separator + "getdown-pro.jar",
        rootDir,
        "crucible-editor"
      };

      // The game sets this one too, it keeps the Steam overlay from drawing over the editor.
      Process getdown = ProcessUtil.runFromDirectory(command, rootDir, true,
        Collections.singletonMap("SteamNoOverlayUIDrawing", "1"));
      _ctx.getApp().getUI(LauncherUI.class).eventHandler.enterGetdownEditorSession(getdown, CRUCIBLE_EDITOR_CLASS);
    }
  }

  protected void startedBooting ()
  {
    isBooting = true;
    this.ui.editorListPaneScroll.setVisible(false);
    this.ui.editorLaunchState.setVisible(true);
    this.ui.editorLaunchFakeProgressBar.setVisible(true);
    this.ui.startFakeProgress();
  }

  public void finishedBooting ()
  {
    isBooting = false;
    this.ui.editorListPaneScroll.setVisible(true);
    this.ui.editorLaunchState.setVisible(false);
    this.ui.editorLaunchFakeProgressBar.setVisible(false);
  }

  private void initEditorTask (Process process)
  {
    // Gets out of the way once the editor shows up, if the user wants so.
    _ctx.getApp().getUI(LauncherUI.class).eventHandler.enterEditorSession(process);

    // wip for discord integration.
  }

  /**
   * Whether editors must wait for the launcher's update check to finish before they can be started.
   * Only the case with auto-updates on, as the launcher may restart into a newer version once it's done.
   */
  public boolean isAwaitingUpdateCheck ()
  {
    return Settings.autoUpdate && !_ctx.getApp().isUpdateCheckFinished();
  }

  public void selectedServerChanged ()
  {
    Server server = _flamingoManager.getSelectedServer();
    if (server != null) {
      this.ui.setOfficialServerSelected(server.isOfficial());
      if (server.isOfficial()) {
        this.ui.footerLabel.setText(_localeManager.getValue("m.powered_by_spiralview", BuildConfig.getSpiralviewVersion()));
      } else {
        this.ui.footerLabel.setText(_localeManager.getValue("m.viewing_editors", server.name));
      }
    }
  }

  @Inject private EditorsUI ui;
  @Inject protected LauncherContext _ctx;

  protected LocaleManager _localeManager;
  protected FlamingoManager _flamingoManager;
  protected ModuleManager _moduleManager;

  public List<Editor> editors = new ArrayList<>();

  public boolean isBooting = false;
  public boolean spiralviewExtracted = false;

  /** Discord Clips hooks into the editors and can bring their frame rate down to a crawl. */
  private static final String DISCORD_CLIPS_PROCESS = "discord_clips";

  /** Crucible Editor's entry point. */
  private static final String CRUCIBLE_EDITOR_CLASS = "com.threerings.projectx.tools.CrucibleSceneEditor";
}
