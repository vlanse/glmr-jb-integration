package dev.vlanse.glmr.bridge;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class GitLabBridge {
    private static final String PROJECT_VM = "org.jetbrains.plugins.gitlab.mergerequest.ui.GitLabProjectViewModel";
    private static final String CONNECTED_VM = "org.jetbrains.plugins.gitlab.mergerequest.ui.GitLabConnectedProjectViewModel";
    private static final String FUNCTION1 = "kotlin.jvm.functions.Function1";
    private static final String DEFAULT_SUFFIX = "$default";
    private static final long MAPPING_TIMEOUT_NANOS = TimeUnit.MINUTES.toNanos(1);
    private static final Logger LOG = Logger.getInstance(GitLabBridge.class);

    private GitLabBridge() {
    }

    enum Checkout {
        NONE,
        BRANCH,
        WORKTREE;

        static Checkout from(String value) {
            if (value == null || value.isBlank()) {
                return NONE;
            }
            for (Checkout checkout : values()) {
                if (checkout.name().equalsIgnoreCase(value.trim())) {
                    return checkout;
                }
            }
            return null;
        }
    }

    // a merge request to open; everything the GitLab plugin needs for it is resolved when the request is made
    interface Request {
        void open(Project project, Consumer<String> warnings);
    }

    static Request request(String iid, Checkout checkout) {
        Opener opener = Opener.create(GitLabBridge.class.getClassLoader(), iid, checkout);
        return (project, warnings) -> open(project, opener, warnings);
    }

    private static void open(Project project, Opener opener, Consumer<String> warnings) {
        ClassLoader loader = GitLabBridge.class.getClassLoader();
        Class<?> projectVmClass = load(loader, PROJECT_VM);
        Object projectVm = project.getService(projectVmClass);
        if (projectVm == null) {
            throw new UnsupportedOperationException("GitLab merge requests are unavailable in this project");
        }

        Class<?> function1 = load(loader, FUNCTION1);
        Object action = Proxy.newProxyInstance(loader, new Class<?>[]{function1}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "invoke":
                    return opener.apply(args[0], warnings);
                case "equals":
                    return proxy == args[0];
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "toString":
                    return "glmr-bridge-open-merge-request";
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        });

        Method activate = findActivate(projectVmClass);
        boolean withDefaults = activate != null && activate.getName().endsWith(DEFAULT_SUFFIX);
        if (activate == null) {
            throw unsupported("activateAndAwaitProject not found in " + PROJECT_VM);
        }

        Class<?>[] types = activate.getParameterTypes();
        int last = withDefaults ? types.length - 2 : types.length;
        Object[] args = new Object[types.length];
        int mask = 0;
        boolean hasAction = false;
        args[0] = projectVm;
        for (int i = 1; i < last; i++) {
            if (types[i].isAssignableFrom(function1)) {
                args[i] = action;
                hasAction = true;
            } else if (!withDefaults && types[i] == long.class) {
                args[i] = MAPPING_TIMEOUT_NANOS;
            } else {
                args[i] = zero(types[i]);
                mask |= 1 << (i - 1);
            }
        }
        if (!hasAction) {
            throw unsupported("activateAndAwaitProject has no action parameter in " + PROJECT_VM);
        }
        args[types.length - 1] = null;
        if (withDefaults) {
            args[types.length - 2] = mask;
        }

        try {
            if (withDefaults) {
                activate.invoke(null, args);
            } else {
                activate.invoke(projectVm, args);
            }
            LOG.info("glmr bridge: merge request " + opener.iid + " requested in " + project.getName() + " (checkout=" + opener.checkout + ")");
        } catch (IllegalAccessException e) {
            throw unsupported("activateAndAwaitProject is not accessible: " + e);
        } catch (InvocationTargetException e) {
            throw unwrap(e);
        }
    }

    private static UnsupportedOperationException unsupported(String message) {
        return new UnsupportedOperationException("unsupported GitLab plugin version: " + message);
    }

    private static Class<?> load(ClassLoader loader, String name) {
        try {
            return Class.forName(name, true, loader);
        } catch (ClassNotFoundException e) {
            throw unsupported("class not found: " + name);
        }
    }

    private static Method findActivate(Class<?> type) {
        Method plain = null;
        for (Method method : methods(type)) {
            String name = method.getName();
            if (!name.startsWith("activateAndAwaitProject")) {
                continue;
            }
            if (name.endsWith(DEFAULT_SUFFIX)) {
                return method;
            }
            if (plain == null) {
                plain = method;
            }
        }
        return plain;
    }

    private static Method find(Class<?> type, String name, int parameterCount) {
        for (Method method : methods(type)) {
            if (method.getParameterCount() == parameterCount && sameName(method.getName(), name)) {
                return method;
            }
        }
        return null;
    }

    private static boolean sameName(String candidate, String name) {
        return candidate.equals(name) || candidate.startsWith(name + "-");
    }

    private static List<Method> methods(Class<?> type) {
        List<Method> result = new ArrayList<>();
        for (Method method : type.getMethods()) {
            if (!method.isSynthetic() || method.getName().endsWith(DEFAULT_SUFFIX)) {
                result.add(method);
            }
        }
        for (Method method : type.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers()) && method.getName().endsWith(DEFAULT_SUFFIX)) {
                method.setAccessible(true);
                result.add(method);
            }
        }
        return result;
    }

    private static Object zero(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == char.class) {
            return '\0';
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        return 0;
    }

    private static Object enumConstant(Class<?> type, String name) {
        Object[] constants = type.getEnumConstants();
        if (constants == null || constants.length == 0) {
            return null;
        }
        for (Object constant : constants) {
            if (((Enum<?>) constant).name().equals(name)) {
                return constant;
            }
        }
        return constants[0];
    }

    private static RuntimeException unwrap(ReflectiveOperationException e) {
        Throwable cause = e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e;
        return cause instanceof RuntimeException ? (RuntimeException) cause : new RuntimeException(cause);
    }

    private static final class Opener {
        private final String iid;
        private final Checkout checkout;
        private final Object unit;
        private final Method infoAndDiff;
        private final Method details;
        private final Object place;
        private final Method timeline;
        private final Switcher switcher;

        private Opener(String iid, Checkout checkout, Object unit, Method infoAndDiff, Method details, Object place,
                       Method timeline, Switcher switcher) {
            this.iid = iid;
            this.checkout = checkout;
            this.unit = unit;
            this.infoAndDiff = infoAndDiff;
            this.details = details;
            this.place = place;
            this.timeline = timeline;
            this.switcher = switcher;
        }

        static Opener create(ClassLoader loader, String iid, Checkout checkout) {
            Class<?> vm = load(loader, CONNECTED_VM);
            Object unit;
            try {
                unit = load(loader, "kotlin.Unit").getField("INSTANCE").get(null);
            } catch (ReflectiveOperationException e) {
                throw unsupported("kotlin.Unit.INSTANCE is not accessible");
            }

            Method infoAndDiff = find(vm, "openMergeRequestInfoAndDiff", 1);
            Method details = null;
            Object place = null;
            Method timeline = null;
            if (infoAndDiff == null) {
                details = find(vm, "openMergeRequestDetails", 3);
                timeline = find(vm, "openMergeRequestTimeline", 2);
                if (details == null || timeline == null) {
                    throw unsupported("no way to open a merge request in " + CONNECTED_VM);
                }
                place = enumConstant(details.getParameterTypes()[1], "ACTION");
            }
            return new Opener(iid, checkout, unit, infoAndDiff, details, place, timeline, Switcher.create(vm, checkout));
        }

        Object apply(Object connectedVm, Consumer<String> warnings) {
            try {
                if (switcher.inWorktree(connectedVm, iid, warnings)) {
                    switcher.worktree.invoke(connectedVm, iid);
                } else {
                    if (switcher.branch != null && !switcher.isCheckedOut(connectedVm, iid)) {
                        switcher.branch.invoke(connectedVm, iid);
                    }
                    open(connectedVm);
                }
                return unit;
            } catch (ReflectiveOperationException e) {
                throw unwrap(e);
            }
        }

        private void open(Object connectedVm) throws ReflectiveOperationException {
            if (infoAndDiff != null) {
                infoAndDiff.invoke(connectedVm, iid);
            } else {
                ApplicationManager.getApplication().invokeAndWait(() -> {
                    try {
                        details.invoke(connectedVm, iid, place, false);
                        timeline.invoke(connectedVm, iid, false);
                    } catch (ReflectiveOperationException e) {
                        throw unwrap(e);
                    }
                }, ModalityState.defaultModalityState());
            }
        }
    }

    // how the merge request branch gets into a working tree
    private static final class Switcher {
        private final Method branch;
        private final Method worktree;
        private final Method checkedOut;
        private final Method canUseWorktree;

        private Switcher(Method branch, Method worktree, Method checkedOut, Method canUseWorktree) {
            this.branch = branch;
            this.worktree = worktree;
            this.checkedOut = checkedOut;
            this.canUseWorktree = canUseWorktree;
        }

        static Switcher create(Class<?> vm, Checkout checkout) {
            if (checkout == Checkout.NONE) {
                return new Switcher(null, null, null, null);
            }
            Method checkedOut = find(vm, "isCheckedOut", 1);
            if (checkedOut == null) {
                throw unsupported("isCheckedOut not found in " + CONNECTED_VM);
            }
            if (checkout == Checkout.BRANCH) {
                Method branch = find(vm, "checkoutMergeRequest", 1);
                if (branch == null) {
                    throw unsupported("checkoutMergeRequest not found in " + CONNECTED_VM);
                }
                return new Switcher(branch, null, checkedOut, null);
            }
            Method worktree = find(vm, "checkoutMergeRequestInNewWorktree", 1);
            Method canUseWorktree = find(vm, "getCanCheckoutInNewWorktree", 0);
            if (worktree == null || canUseWorktree == null) {
                throw unsupported("checkoutMergeRequestInNewWorktree not found in " + CONNECTED_VM);
            }
            return new Switcher(null, worktree, checkedOut, canUseWorktree);
        }

        boolean isCheckedOut(Object connectedVm, String iid) throws ReflectiveOperationException {
            return (boolean) checkedOut.invoke(connectedVm, iid);
        }

        // a worktree is due when it was asked for, the branch is not the current one and the project can have worktrees
        boolean inWorktree(Object connectedVm, String iid, Consumer<String> warnings) throws ReflectiveOperationException {
            if (worktree == null || isCheckedOut(connectedVm, iid)) {
                return false;
            }
            if (!(boolean) canUseWorktree.invoke(connectedVm)) {
                warnings.accept("Merge request !" + iid + " cannot be opened in a worktree of this project, opening it in the current one instead.");
                return false;
            }
            return true;
        }
    }
}
