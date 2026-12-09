package me.aap.fermata.auto;

import android.graphics.Rect;
import android.view.ViewGroup;
import java.util.Properties;
import org.junit.Test;
import static org.junit.Assert.*;

public class RailProfileTest {
	public enum Window { MAIN, IMMERSIVE, MAP, MAP_COMPAT, ACTIVITY_COMPAT }
	public static class Display {
		public static final Display primary = new Display();
	}
	public static class Layout {
		public ViewGroup view;
		public Display id;
		public int e(Window window) { return 0; }
		public int radiusλ(Window window) { return 0; }
		public void snapshot(Rect bounds) {}
		public void resize() {}
		public void disconnect() {}
	}

	private Properties names() {
		var p = new Properties();
		p.setProperty("layout", Layout.class.getName());
		p.setProperty("window", Window.class.getName());
		p.setProperty("window.ACTIVITY", "MAIN");
		p.setProperty("layoutRoot", "view");
		p.setProperty("displayId", "id");
		p.setProperty("displayIdType", Display.class.getName());
		p.setProperty("primaryDisplay", "primary");
		p.setProperty("collect", "snapshot");
		p.setProperty("relayout", "resize");
		p.setProperty("disconnect", "disconnect");
		return p;
	}

	@Test public void signedProfileCanNamePackagedClassesAndRenamedMembers() throws Exception {
		var p = names();
		p.setProperty("cornerRadius", "radiusλ");
		assertEquals(Layout.class.getMethod("radiusλ", Window.class),
				new RailProfile(getClass().getClassLoader(), p).regions.cornerRadius);
	}

	@Test public void legacyProfileUsesOriginalRadiusMethod() throws Exception {
		assertEquals(Layout.class.getMethod("e", Window.class),
				new RailProfile(getClass().getClassLoader(), names()).regions.cornerRadius);
	}

	@Test public void scalesOnlyPrimaryAppWindowsAndRestoresTheHostRadius() throws Exception {
		var regions = new RailProfile(getClass().getClassLoader(), names()).regions;
		var host = new Layout();
		host.id = Display.primary;
		assertEquals(25, regions.windowRadius(host, Window.MAIN, 25));
		regions.setAppearance(false, false, 50);
		assertEquals(13, regions.windowRadius(host, Window.MAIN, 25));
		assertEquals(25, regions.windowRadius(host, null, 25));
		host.id = new Display();
		assertEquals(25, regions.windowRadius(host, Window.MAIN, 25));
		host.id = Display.primary;
		regions.setAppearance(false, false, 0);
		assertEquals(0, regions.windowRadius(host, Window.MAIN, 25));
		regions.setAppearance(false, false, 100);
		assertEquals(25, regions.windowRadius(host, Window.MAIN, 25));
	}

	@Test(expected = NoSuchMethodException.class)
	public void rejectsMethodWithWrongParameters() throws Exception {
		var p = names();
		p.setProperty("cornerRadius", "snapshot");
		new RailProfile(getClass().getClassLoader(), p);
	}
}
