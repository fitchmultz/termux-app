package com.termux.app.terminal;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Looper;
import android.widget.EditText;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TestApplication;
import com.termux.app.TermuxService;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TextStyle;

import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.nio.charset.StandardCharsets;
import java.util.Properties;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = TestApplication.class,
    qualifiers = "w900dp-h1000dp-night-mdpi", shadows = TestSessions.NoPty.class)
public class SystemPaletteTest {
    @Rule public final TestArtifacts artifacts = new TestArtifacts();

    private TerminalSession session(String name, TermuxShellManager manager) {
        TerminalSession terminal = TestSessions.register(name, manager);
        byte[] output = ("\033[?2031h" + name + "\r\nReady for your next command.\r\n").getBytes(StandardCharsets.UTF_8);
        terminal.getEmulator().append(output, output.length);
        return terminal;
    }

    @Test
    public void systemAppearanceUpdatesVisibleAndHiddenSessionsWithoutLosingDrafts() throws Exception {
        Properties dark = new Properties();
        dark.setProperty("background", "#000000");
        dark.setProperty("foreground", "#ffffff");
        dark.setProperty("cursor", "#ffffff");
        Application app = RuntimeEnvironment.getApplication();
        TermuxShellManager manager = TermuxShellManager.init(app);
        manager.mTermuxSessions.clear();
        int[] colors = TerminalColors.COLOR_SCHEME.mDefaultColors;
        int[] original = colors.clone();
        var service = Robolectric.buildService(TermuxService.class);
        try {
            TerminalColors.COLOR_SCHEME.updateWith(dark);
            TerminalSession first = session("first", manager);
            TerminalSession second = session("second", manager);
            TerminalSession hidden = session("hidden", manager);
            TermuxAppSharedProperties.init(app);
            service.create();
            Shadows.shadowOf(app).setComponentNameAndServiceForBindService(
                new ComponentName(app, TermuxService.class), service.get().onBind(new Intent(app, TermuxService.class)));
            try (var controller = Robolectric.buildActivity(TermuxActivity.class).setup()) {
                TermuxActivity activity = controller.get();
                activity.getTerminalPanes().showSession(first);
                activity.getTerminalPanes().openBeside(second);
                activity.showEvidenceDock();
                EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
                editor.setText("Unsent draft");
                TestActivities.size(activity.findViewById(R.id.activity_termux_root_view), 900, 650);
                artifacts.capture(activity.findViewById(R.id.activity_termux_root_view), "palette-dark");
                assertEquals(0xff000000, first.getEmulator().mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND]);

                RuntimeEnvironment.setQualifiers("+notnight");
                controller.configurationChange();
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                activity = controller.get();
                assertSame(second, activity.getTerminalView().getCurrentSession());
                assertEquals("Unsent draft", ((EditText) activity.findViewById(R.id.terminal_toolbar_stacked_text_input)).getText().toString());
                for (TerminalSession terminal : new TerminalSession[]{first, second, hidden}) {
                    assertEquals(0xffeff1f5, terminal.getEmulator().mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND]);
                    assertEquals(0xff4c4f69, terminal.getEmulator().mColors.mCurrentColors[TextStyle.COLOR_INDEX_FOREGROUND]);
                    assertEquals("\033[?997;2n", TestSessions.input(terminal));
                }
                TestActivities.size(activity.findViewById(R.id.activity_termux_root_view), 900, 650);
                artifacts.capture(activity.findViewById(R.id.activity_termux_root_view), "palette-light");

                RuntimeEnvironment.setQualifiers("+night");
                controller.configurationChange();
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                for (TerminalSession terminal : new TerminalSession[]{first, second, hidden}) {
                    assertEquals(0xff000000, terminal.getEmulator().mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND]);
                    assertEquals("\033[?997;1n", TestSessions.input(terminal));
                }
            }
        } finally {
            manager.mTermuxSessions.clear();
            try {
                service.destroy();
            } finally {
                System.arraycopy(original, 0, colors, 0, colors.length);
            }
        }
    }
}
