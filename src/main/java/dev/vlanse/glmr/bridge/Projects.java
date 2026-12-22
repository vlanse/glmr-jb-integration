package dev.vlanse.glmr.bridge;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.util.Computable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

final class Projects {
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
}
