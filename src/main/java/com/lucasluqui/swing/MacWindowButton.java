package com.lucasluqui.swing;

import javax.swing.*;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;

/**
 * A window button that looks like the ones macOS puts on its title bars.
 */
public final class MacWindowButton extends JButton
{
  public enum Type
  {
    CLOSE(new Color(255, 95, 87)),
    MINIMIZE(new Color(254, 188, 46)),

    /** Has no symbol, it's only meant to be shown disabled. */
    ZOOM(new Color(40, 200, 64));

    Type (Color color)
    {
      this.color = color;
    }

    private final Color color;
  }

  public MacWindowButton (Type type)
  {
    this.type = type;
    setRolloverEnabled(true);
    setOpaque(false);
    setContentAreaFilled(false);

    // macOS keeps the regular cursor over these.
    HandCursor.uninstall(this);
    setCursor(Cursor.getDefaultCursor());
  }

  /**
   * Has the given buttons react together when any of them is hovered.
   */
  public static void group (MacWindowButton... buttons)
  {
    for (MacWindowButton button : buttons) {
      button.group = buttons;
      button.addChangeListener(e -> {
        for (MacWindowButton other : buttons) other.repaint();
      });
    }
  }

  @Override
  protected void fireActionPerformed (ActionEvent event)
  {
    // The window goes away from under the mouse, which would leave it looking hovered once it's back.
    getModel().setRollover(false);
    super.fireActionPerformed(event);
  }

  @Override
  protected void paintComponent (Graphics g)
  {
    boolean hovered = isGroupHovered();
    Window window = SwingUtilities.getWindowAncestor(this);
    boolean lit = isEnabled() && (hovered || window == null || window.isActive());

    Color fill = lit ? type.color : INACTIVE;
    if (getModel().isArmed() && getModel().isPressed()) fill = fill.darker();

    Graphics2D g2 = (Graphics2D) g.create();
    try {
      g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
      g2.translate(getWidth() / 2.0, getHeight() / 2.0);

      double diameter = Scale.px(DIAMETER);
      g2.setColor(fill);
      g2.fill(new Ellipse2D.Double(-diameter / 2, -diameter / 2, diameter, diameter));

      if (lit && hovered) {
        g2.setColor(SYMBOL);
        g2.setStroke(new BasicStroke(Scale.px(1.3f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        if (type == Type.CLOSE) {
          // A single shape, otherwise the see-through strokes would show where they cross.
          g2.draw(cross(Scale.px(2.3f)));
        } else if (type == Type.MINIMIZE) {
          double r = Scale.px(3f);
          g2.draw(new Line2D.Double(-r, 0, r, 0));
        }
      }
    } finally {
      g2.dispose();
    }
  }

  private static Shape cross (double r)
  {
    Path2D path = new Path2D.Double();
    path.moveTo(-r, -r);
    path.lineTo(r, r);
    path.moveTo(-r, r);
    path.lineTo(r, -r);
    return path;
  }

  private boolean isGroupHovered ()
  {
    for (MacWindowButton button : group) {
      if (button.getModel().isRollover()) return true;
    }
    return false;
  }

  private static final float DIAMETER = 12f;
  private static final Color INACTIVE = new Color(85, 88, 97);
  private static final Color SYMBOL = new Color(0, 0, 0, 140);

  private final Type type;
  private MacWindowButton[] group = {this};
}
