package me.aap.utils.net.http;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.XZOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

class HttpFileDownloaderTest {

	@Test
	void getFileStreamDecodesXz(@TempDir Path tempDir) throws IOException {
		String expected = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><tv><channel id=\"test\"/></tv>";
		File xzFile = tempDir.resolve("epg.xml.xz").toFile();

		try (FileOutputStream fos = new FileOutputStream(xzFile);
				 XZOutputStream xzos = new XZOutputStream(fos, new LZMA2Options(1))) {
			xzos.write(expected.getBytes(StandardCharsets.UTF_8));
		}

		URL url = xzFile.toURI().toURL();
		HttpFileDownloader.Status status = new HttpFileDownloader.Status() {
			@Override
			public URL getUrl() {
				return url;
			}

			@Override
			public String getEtag() {
				return null;
			}

			@Override
			public Throwable getFailure() {
				return null;
			}

			@Override
			public long bytesDownloaded() {
				return xzFile.length();
			}

			@Override
			public long getLength() {
				return xzFile.length();
			}

			@Override
			public File getLocalFile() {
				return xzFile;
			}

			@Override
			public String getContentEncoding() {
				return "xz";
			}
		};

		try (InputStream in = status.getFileStream(true);
				 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
			byte[] buf = new byte[1024];
			int n;
			while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
			assertEquals(expected, out.toString(StandardCharsets.UTF_8));
		}
	}
}
