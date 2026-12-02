import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Lists, for every jar of a classpath, the call sites that native-image needs reflection metadata
 * for, the META-INF/services providers and the metadata the jar ships itself.
 *
 * <pre>
 * sbt runtimeClasspathFile
 * java -cp "$(find ~/.cache/coursier ~/Library/Caches/Coursier -name 'asm-9*.jar' | head -1)" \
 *   ci/ReflectionAudit.java target/runtime-classpath.txt
 * </pre>
 *
 * The call sites are found in the bytecode, so a library that builds the target names at run time
 * still shows up; what the names are has to be read from the reported class and method.
 */
public class ReflectionAudit {
  private static final Set<String> OWNERS = Set.of("java/lang/Class", "java/lang/reflect/Field",
      "java/lang/reflect/Method", "java/lang/reflect/Constructor", "java/lang/reflect/Proxy",
      "java/lang/reflect/Array", "java/util/ServiceLoader", "java/beans/Introspector",
      "java/lang/invoke/MethodHandles$Lookup", "java/lang/invoke/MethodHandles",
      "java/io/ObjectInputStream", "java/io/ObjectOutputStream", "java/lang/ClassLoader",
      "java/lang/reflect/AccessibleObject", "java/lang/reflect/RecordComponent");
  private static final Set<String> NAMES = Set.of("forName", "getDeclaredFields", "getFields",
      "getDeclaredField", "getField", "getDeclaredMethods", "getMethods", "getMethod",
      "getDeclaredMethod", "getDeclaredConstructors", "getConstructors", "getConstructor",
      "getDeclaredConstructor", "newInstance", "invoke", "get", "set", "load", "newProxyInstance",
      "getResource", "getResourceAsStream", "findVirtual", "findStatic", "findGetter",
      "findSetter", "findConstructor", "findVarHandle", "getBeanInfo", "getRecordComponents",
      "loadClass", "getSystemResourceAsStream", "getSystemResource", "getResources",
      "setAccessible", "trySetAccessible", "readObject", "writeObject", "getEnumConstants",
      "getInterfaces", "getDeclaredClasses", "getClasses", "getNestMembers", "getPermittedSubclasses");

  public static void main(String[] args) throws Exception {
    for (String line : Files.readAllLines(Path.of(args[0]))) {
      if (line.isBlank() || !line.endsWith(".jar")) continue;
      Path jar = Path.of(line.trim());
      // calls[target] -> classes (class#method) that make them
      Map<String, Set<String>> calls = new TreeMap<>();
      List<String> services = new ArrayList<>();
      List<String> shipped = new ArrayList<>();
      int classes = 0;
      try (ZipFile zip = new ZipFile(jar.toFile())) {
        var entries = Collections.list(zip.entries());
        for (ZipEntry e : entries) {
          String n = e.getName();
          if (n.startsWith("META-INF/services/") && !e.isDirectory()) {
            try (InputStream in = zip.getInputStream(e)) {
              services.add(n.substring(18) + " -> "
                  + new String(in.readAllBytes()).lines().filter(l -> !l.isBlank() && !l.startsWith("#")).toList());
            }
          }
          if (n.startsWith("META-INF/native-image/") && !e.isDirectory()) shipped.add(n);
          if (!n.endsWith(".class") || n.startsWith("META-INF/versions/") || n.equals("module-info.class")) continue;
          classes++;
          try (InputStream in = zip.getInputStream(e)) {
            ClassReader cr = new ClassReader(in);
            cr.accept(new ClassVisitor(Opcodes.ASM9) {
              String cls;
              @Override public void visit(int v, int a, String name, String s, String sup, String[] i) { cls = name; }
              @Override public MethodVisitor visitMethod(int a, String mname, String d, String s, String[] ex) {
                return new MethodVisitor(Opcodes.ASM9) {
                  @Override public void visitMethodInsn(int op, String owner, String name, String desc, boolean itf) {
                    if (OWNERS.contains(owner) && NAMES.contains(name)) {
                      calls.computeIfAbsent(owner.substring(owner.lastIndexOf('/') + 1) + "." + name,
                          k -> new TreeSet<>()).add(cls.replace('/', '.') + "#" + mname);
                    }
                  }
                };
              }
            }, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
          }
        }
      }
      if (calls.isEmpty() && services.isEmpty() && shipped.isEmpty()) continue;
      System.out.println("== " + jar.getFileName() + " (" + classes + " classes)");
      for (String s : shipped) System.out.println("  ships " + s);
      for (String s : services) System.out.println("  service " + s);
      for (var c : calls.entrySet()) {
        var sites = c.getValue();
        System.out.println("  " + c.getKey() + " x" + sites.size() + " e.g. "
            + sites.stream().limit(3).toList());
      }
    }
  }
}
