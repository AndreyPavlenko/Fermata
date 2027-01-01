import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Collections;
import java.util.jar.JarFile;

/** Links every class of the jars in the given directory and fails on broken bytecode. */
public class VerifyJars {
	public static void main(String[] args) throws Exception {
		var jars = new File(args[0]).listFiles((dir, name) -> name.endsWith(".jar"));
		var urls = new URL[jars.length];
		for (int i = 0; i < jars.length; i++) urls[i] = jars[i].toURI().toURL();
		int ok = 0, bad = 0, skipped = 0;

		try (var loader = new URLClassLoader(urls)) {
			for (var jar : jars) {
				try (var file = new JarFile(jar)) {
					for (var entry : Collections.list(file.entries())) {
						var path = entry.getName();
						if (!path.endsWith(".class") || path.startsWith("META-INF/") || path.endsWith("module-info.class")) continue;
						var name = path.substring(0, path.length() - 6).replace('/', '.');
						try {
							// Reflection links, and so verifies, the class without running its initializer.
							Class.forName(name, false, loader).getDeclaredMethods();
							ok++;
						} catch (NoClassDefFoundError e) {
							// An optional dependency is missing.
							skipped++;
						} catch (LinkageError e) {
							bad++;
							System.err.println(name + " (" + jar.getName() + "): " + e);
						}
					}
				}
			}
		}

		System.out.println("Linked: " + ok + ", broken: " + bad + ", skipped: " + skipped);
		if (bad != 0 || ok == 0) System.exit(1);
	}
}
