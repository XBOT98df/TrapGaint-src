import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/** Fast build-time validation for classfile compatibility inside agent JARs. */
public final class AgentJarVerifier {
    private AgentJarVerifier() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("usage: AgentJarVerifier <jar> <maximum-major>");
        }

        int maximumMajor = Integer.parseInt(args[1]);
        int classCount = 0;
        JarFile jar = new JarFile(args[0]);
        try {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory() || !entry.getName().endsWith(".class")) {
                    continue;
                }

                classCount++;
                InputStream input = jar.getInputStream(entry);
                try {
                    byte[] header = new byte[8];
                    readFully(input, header);
                    if ((header[0] & 0xFF) != 0xCA || (header[1] & 0xFF) != 0xFE
                            || (header[2] & 0xFF) != 0xBA || (header[3] & 0xFF) != 0xBE) {
                        throw new IOException("invalid class magic: " + entry.getName());
                    }
                    int major = ((header[6] & 0xFF) << 8) | (header[7] & 0xFF);
                    if (major > maximumMajor) {
                        throw new IOException("classfile major " + major + " exceeds "
                                + maximumMajor + ": " + entry.getName());
                    }
                } finally {
                    input.close();
                }
            }
        } finally {
            jar.close();
        }

        if (classCount == 0) {
            throw new IOException("agent JAR contains no class files: " + args[0]);
        }
    }

    private static void readFully(InputStream input, byte[] bytes) throws IOException {
        int offset = 0;
        while (offset < bytes.length) {
            int read = input.read(bytes, offset, bytes.length - offset);
            if (read < 0) {
                throw new EOFException("truncated classfile header");
            }
            offset += read;
        }
    }
}
