package android.content;
import java.io.File;
public class Context {
    private final File dir;
    public Context(File dir) { this.dir = dir; }
    public Context getApplicationContext() { return this; }
    public File getDatabasePath(String name) { return new File(dir, name); }
    public File getFilesDir() { return dir; }
}
