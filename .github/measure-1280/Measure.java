import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/** 一時的な測定（#1280）。DiskFileSystem が呼ぶのと同じ JVM の API を、CI の Linux で測る。マージの前に消す */
public class Measure {
    interface Op {
        void run() throws IOException;
    }

    static long sink;

    static void measure(String name, int units, int reps, Op op) throws IOException {
        for (int i = 0; i < reps; i++) op.run();
        long[] t = new long[reps];
        for (int i = 0; i < reps; i++) {
            long start = System.nanoTime();
            op.run();
            t[i] = System.nanoTime() - start;
        }
        Arrays.sort(t);
        System.out.printf("RESULT %s: median %.2f us, p90 %.2f us%n", name, t[reps / 2] / 1000.0 / units, t[reps * 9 / 10] / 1000.0 / units);
    }

    static BasicFileAttributes attrs(Path p) throws IOException {
        return Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    static void listNames(Path dir) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path p : stream) if (p.getFileName().toString().equalsIgnoreCase("none")) sink++;
        }
    }

    static void listWithAttrs(Path dir) throws IOException {
        Files.walkFileTree(dir, Set.of(), 1, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes a) {
                sink += file.getFileName().toString().length() + (a.isDirectory() ? 1 : 0);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    public static void main(String[] args) throws IOException {
        Path root = Files.createTempDirectory(Path.of("").toAbsolutePath(), "measure");
        System.out.println("RESULT java " + System.getProperty("java.version") + ", " + System.getProperty("os.name") + " "
            + System.getProperty("os.version") + ", fs " + Files.getFileStore(root).type() + ", cpus " + Runtime.getRuntime().availableProcessors());

        for (int n : new int[] {10, 1000, 4000}) {
            Path dir = Files.createDirectory(root.resolve("n" + n));
            for (int i = 0; i < n; i++) Files.createFile(dir.resolve("f" + i));
            measure("list names (newDirectoryStream), per name, " + n + " entries", n, 200, () -> listNames(dir));
            measure("list with attrs (walkFileTree), per name, " + n + " entries", n, 200, () -> listWithAttrs(dir));
        }

        Path file = root.resolve("n1000").resolve("f1");
        measure("readAttributes, depth 2, per call", 1000, 100, () -> {
            for (int i = 0; i < 1000; i++) sink += attrs(file).size();
        });
        measure("FileChannel open+close, per call", 100, 100, () -> {
            for (int i = 0; i < 100; i++) FileChannel.open(file, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)).close();
        });
        Path created = root.resolve("n10").resolve("created");
        measure("createFile+delete, per call", 200, 100, () -> {
            for (int i = 0; i < 100; i++) {
                Files.createFile(created);
                Files.delete(created);
            }
        });
        Path a = Files.createFile(root.resolve("a"));
        Path b = root.resolve("b");
        measure("rename, per call", 200, 100, () -> {
            for (int i = 0; i < 100; i++) {
                Files.move(a, b);
                Files.move(b, a);
            }
        });

        List<Path> levels = new ArrayList<>();
        Path p = root.resolve("deep");
        Files.createDirectory(p);
        levels.add(p);
        for (int i = 0; i < 128; i++) {
            p = Files.createDirectory(p.resolve("d"));
            levels.add(p);
        }
        Path bottom = p;
        measure("readAttributes, depth 128, per call", 100, 200, () -> {
            for (int i = 0; i < 100; i++) sink += attrs(bottom).size();
        });
        measure("128 levels, known names (attrs per level), per whole path", 1, 200, () -> {
            for (Path level : levels) sink += attrs(level).size();
        });
        measure("128 levels, first time (list+attrs per level), per whole path", 1, 200, () -> {
            for (int i = 0; i < 128; i++) {
                listNames(levels.get(i));
                sink += attrs(levels.get(i + 1)).size();
            }
        });
        System.out.println("RESULT sink " + sink);
    }
}
