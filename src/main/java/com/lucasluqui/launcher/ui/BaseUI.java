package com.lucasluqui.launcher.ui;

import com.lucasluqui.swing.FontIcon;
import com.lucasluqui.swing.MacWindowButton;
import com.lucasluqui.swing.Scale;
import com.formdev.flatlaf.FlatClientProperties;
import com.lucasluqui.launcher.CustomColors;
import com.lucasluqui.util.ColorUtil;
import com.lucasluqui.util.SystemUtil;
import jiconfont.icons.font_awesome.FontAwesome;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseListener;
import java.awt.event.MouseMotionListener;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.event.WindowStateListener;
import java.awt.geom.RoundRectangle2D;

import static com.lucasluqui.launcher.Log.log;

public abstract class BaseUI
{
  public BaseUI (int width, int height, boolean displayTitleBar)
  {
    this.width = width;
    this.height = height;
    this.displayTitleBar = displayTitleBar;
  }

  public void init ()
  {
    compose();
  }

  public void initFinished ()
  {

  }

  public abstract void loadOnline ();

  public void switchVisibility ()
  {
    this.guiFrame.setVisible(!this.guiFrame.isVisible());
  }

  private void compose ()
  {
    guiFrame.setBounds(Scale.rect(0, 0, width, height));
    guiFrame.setGlassPane(new BorderPane());
    guiFrame.getGlassPane().setVisible(true);

    if (displayTitleBar) {
      titleBar = new JPanel();
      titleBar.setBounds(Scale.rect(0, 0, width, 35));
      titleBar.setBackground(ColorUtil.getTitleBarColor());
      guiFrame.getContentPane().add(titleBar);


      /*
       * Based on Paul Samsotha's reply @ StackOverflow
       * link: https://stackoverflow.com/questions/24476496/drag-and-resize-undecorated-jframe
       */
      titleBar.addMouseListener(new MouseAdapter()
      {
        public void mousePressed (MouseEvent me)
        {
          pX = me.getX();
          pY = me.getY();
        }
      });
      titleBar.addMouseListener(new MouseAdapter()
      {
        @Override
        public void mousePressed (MouseEvent me)
        {
          pX = me.getX();
          pY = me.getY();
        }

        @Override
        public void mouseDragged (MouseEvent me)
        {
          guiFrame.setLocation(guiFrame.getLocation().x + me.getX() - pX,
            guiFrame.getLocation().y + me.getY() - pY);
        }
      });
      titleBar.addMouseMotionListener(new MouseMotionListener()
      {
        @Override
        public void mouseDragged (MouseEvent me)
        {
          guiFrame.setLocation(guiFrame.getLocation().x + me.getX() - pX,
            guiFrame.getLocation().y + me.getY() - pY);
        }

        @Override
        public void mouseMoved (MouseEvent arg0)
        {
          // Auto-generated method stub
        }
      });
      titleBar.setLayout(null);

      if (SystemUtil.isMac()) {
        composeMacButtons();
      } else {
        composeButtons();
      }
      minimizeButton.addActionListener(e -> minimize());
    }

    returnButton = new JButton(FontIcon.of(FontAwesome.ARROW_LEFT, Scale.px(12), Color.WHITE));
    returnButton.setVisible(false);
    returnButton.setFocusable(false);
    returnButton.setFocusPainted(false);
    //returnButton.setBorder(null);
    returnButton.setBackground(CustomColors.INTERFACE_MAINPANE_BACKGROUND);
    returnButton.putClientProperty(FlatClientProperties.STYLE,
      "arc: 999; borderWidth: 0");
    guiFrame.add(returnButton);
  }

  private void composeButtons ()
  {
    final int BUTTON_WIDTH = 35;
    final int BUTTON_HEIGHT = 35;

    Icon closeIcon = FontIcon.of(FontAwesome.TIMES, Scale.px(17), ColorUtil.getForegroundColor());
    closeButton = new JButton(closeIcon);

    closeButton.setBounds(Scale.rect(width - BUTTON_WIDTH, 0, BUTTON_WIDTH, BUTTON_HEIGHT));
    closeButton.setToolTipText("{SET}");
    closeButton.setFocusPainted(false);
    closeButton.setFocusable(false);
    closeButton.setBackground(null);
    closeButton.setBorder(null);
    titleBar.add(closeButton);

    closeButton.addMouseListener(new MouseListener()
    {
      @Override
      public void mouseClicked (MouseEvent e) {}

      @Override
      public void mousePressed (MouseEvent e) {}

      @Override
      public void mouseReleased (MouseEvent e) {}

      @Override
      public void mouseEntered (MouseEvent e)
      {
        closeButton.setBackground(CustomColors.LIGHT_RED);
      }

      @Override
      public void mouseExited (MouseEvent e)
      {
        closeButton.setBackground(null);
      }
    });

    Icon minimizeIcon = FontIcon.of(FontAwesome.WINDOW_MINIMIZE, Scale.px(12), ColorUtil.getForegroundColor());
    minimizeButton = new JButton(minimizeIcon);

    minimizeButton.setBounds(Scale.rect(width - BUTTON_WIDTH * 2, -7, BUTTON_WIDTH, BUTTON_HEIGHT + 7));
    minimizeButton.setToolTipText("{SET}");
    minimizeButton.setFocusPainted(false);
    minimizeButton.setFocusable(false);
    minimizeButton.setBackground(null);
    minimizeButton.setBorder(null);
    titleBar.add(minimizeButton);
  }

  /**
   * macOS-specific window buttons.
   */
  private void composeMacButtons ()
  {
    MacWindowButton close = new MacWindowButton(MacWindowButton.Type.CLOSE);
    MacWindowButton minimize = new MacWindowButton(MacWindowButton.Type.MINIMIZE);
    MacWindowButton zoom = new MacWindowButton(MacWindowButton.Type.ZOOM);
    MacWindowButton.group(close, minimize, zoom);

    // Side by side, so that moving the mouse from one to the other doesn't leave the group.
    close.setBounds(Scale.rect(8, 8, 20, 19));
    minimize.setBounds(Scale.rect(28, 8, 20, 19));
    zoom.setBounds(Scale.rect(48, 8, 20, 19));

    for (JButton button : new JButton[]{close, minimize, zoom}) {
      button.setFocusPainted(false);
      button.setFocusable(false);
      button.setBorder(null);
      titleBar.add(button);
    }

    close.setToolTipText("{SET}");
    minimize.setToolTipText("{SET}");

    // Our windows can't be resized. macOS still shows the button on those, grayed out.
    zoom.setEnabled(false);

    // They're grayed out while the window is inactive.
    guiFrame.addWindowListener(new WindowAdapter()
    {
      @Override
      public void windowActivated (WindowEvent e)
      {
        titleBar.repaint();
      }

      @Override
      public void windowDeactivated (WindowEvent e)
      {
        titleBar.repaint();
      }
    });

    closeButton = close;
    minimizeButton = minimize;
  }

  /**
   * Raises the window above every other one. Or at least attempts to...
   */
  public void bringToFront ()
  {
    if (!guiFrame.isShowing()) return;
    guiFrame.setAlwaysOnTop(true);
    guiFrame.toFront();
    guiFrame.requestFocus();
    guiFrame.setAlwaysOnTop(false);
  }

  /**
   * Minimizes the window on purpose, so {@link #keepUpOnBoot} leaves it alone.
   */
  public void minimize ()
  {
    minimizedOnPurpose = true;
    guiFrame.setState(Frame.ICONIFIED);
  }

  /**
   * Every now and then the window gets minimized on its own right after showing up on boot, with nothing on our
   * side asking for it. For a little while, put it back up whenever that happens, unless the user minimized it.
   *
   * @param duration For how long to keep it up, in milliseconds.
   */
  public void keepUpOnBoot (long duration)
  {
    long deadline = System.currentTimeMillis() + duration;
    guiFrame.addWindowStateListener(new WindowStateListener()
    {
      @Override
      public void windowStateChanged (WindowEvent e)
      {
        if (System.currentTimeMillis() > deadline) {
          guiFrame.removeWindowStateListener(this);
          return;
        }
        if ((e.getNewState() & Frame.ICONIFIED) == 0 || minimizedOnPurpose) return;

        // The trace tells whether it came from the OS (just event dispatching) or something within the launcher.
        log.warning("Window got minimized on its own during boot, restoring it",
          "oldState", e.getOldState(), "newState", e.getNewState(), new Throwable("Minimized from"));
        SwingUtilities.invokeLater(() -> {
          guiFrame.setState(Frame.NORMAL);
          bringToFront();
        });
      }
    });
  }

  private class BorderPane extends JPanel
  {
    BorderPane ()
    {
      setOpaque(false);
      setFocusable(false);
      setEnabled(false);
    }

    @Override
    protected void paintComponent (Graphics g)
    {
      super.paintComponent(g);
      Graphics2D g2 = (Graphics2D) g.create();

      g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
        RenderingHints.VALUE_ANTIALIAS_ON);

      Shape border = new RoundRectangle2D.Double(
        0.5,
        0.5,
        Scale.px(width) - 1,
        Scale.px(height) - 1,
        Scale.px(15), Scale.px(15));

      g2.setColor(CustomColors.INTERFACE_DEFAULT_WINDOW_BORDER);
      g2.setStroke(new BasicStroke(1));
      g2.draw(border);

      g2.dispose();
    }
  }

  public void selectedServerChanged ()
  {}

  public void specialKeyPressed ()
  {}

  public void specialKeyReleased ()
  {}

  public void toggleElementsBlock (boolean block)
  {
    if (this.displayTitleBar) this.closeButton.setEnabled(!block);
  }

  public JPanel getPanel ()
  {
    return this.panel;
  }

  protected int pY = 0, pX = 0;
  protected int width;
  protected int height;
  protected boolean displayTitleBar;

  public JFrame guiFrame = new JFrame();
  public JPanel panel;
  protected JPanel titleBar;
  public JButton returnButton;
  protected JButton closeButton;
  protected JButton minimizeButton;

  /** Whether the window was ever minimized through {@link #minimize()}. */
  private boolean minimizedOnPurpose = false;
}
