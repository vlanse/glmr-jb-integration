package dev.vlanse.glmr.bridge;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.util.Computable;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

final class Projects {
    private static final String PROJECT_UTIL = "com.intellij.ide.impl.ProjectUtil";

    private Projects() {
    }

    static Project findOpen(String path) {
        Path target;
        try {
            target = Path.of(path).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            return null;
        }
        return ApplicationManager.getApplication().runReadAction((Computable<Project>) () -> {
            for (Project project : ProjectManager.getInstance().getOpenProjects()) {
                String basePath = project.getBasePath();
                if (basePath != null && sameFile(target, Path.of(basePath))) {
                    return project;
                }
            }
            return null;
        });
    }

    // the directory of a project that is not open yet, null when there is no such directory
    static Path directory(String path) {
        try {
            Path dir = Path.of(path).toAbsolutePath().normalize();
            return Files.isDirectory(dir) ? dir : null;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    static boolean canOpen() {
        return OpenProject.method != null;
    }

    // opens the project the way the IDE does it for the user, so frames, tabs and dialogs are its business;
    // must run on the EDT, null when the IDE did not open it
    static Project open(Path directory) {
        if (OpenProject.method == null) {
            throw new UnsupportedOperationException("unsupported IDE version: " + PROJECT_UTIL + " cannot open a project from the bridge");
        }
        try {
            return (Project) OpenProject.method.invoke(OpenProject.receiver,
                    OpenProject.takesPath ? directory : directory.toString(), null, false);
        } catch (IllegalAccessException | InvocationTargetException | RuntimeException e) {
            throw new RuntimeException("the project " + directory + " was not opened", e);
        }
    }

    private static boolean sameFile(Path a, Path b) {
        if (a.equals(b)) {
            return true;
        }
        try {
            return Files.isSameFile(a, b);
        } catch (IOException e) {
            return false;
        }
    }

    // the method that opens a project and the object to call it on; its shape differs between IDE versions:
    // it is an instance method of the ProjectUtil object in 2026.3, a static one before that
    private static final class OpenProject {
        static final Method method;
        static final Object receiver;
        static final boolean takesPath;

        static {
            Method found = null;
            Object owner = null;
            boolean path = false;
            try {
                Class<?> util = Class.forName(PROJECT_UTIL);
                // in the order of preference: openOrImport (Path) also opens a directory that is not a project yet,
                // then openProject (String) and openOrImport (String), which need an existing project
                for (Object[] candidate : new Object[][]{{"openOrImport", Path.class}, {"openProject", String.class}, {"openOrImport", String.class}}) {
                    found = find(util, (String) candidate[0], (Class<?>) candidate[1]);
                    if (found != null) {
                        owner = Modifier.isStatic(found.getModifiers()) ? null : util.getField("INSTANCE").get(null);
                        path = candidate[1] == Path.class;
                        break;
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                found = null; // this IDE cannot open a project from the bridge
            }
            method = found;
            receiver = owner;
            takesPath = path;
        }

        private static Method find(Class<?> util, String name, Class<?> firstParameter) {
            for (Method method : util.getMethods()) {
                Class<?>[] types = method.getParameterTypes();
                if (method.getName().equals(name) && types.length == 3
                        && types[0] == firstParameter && Project.class.isAssignableFrom(types[1]) && types[2] == boolean.class) {
                    return method;
                }
            }
            return null;
        }
    }
}
