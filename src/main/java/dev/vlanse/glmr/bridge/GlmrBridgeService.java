package dev.vlanse.glmr.bridge;

import com.intellij.ide.plugins.IdeaPluginDescriptor;
import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.notification.Notification;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.notification.Notifications;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.SystemInfo;
import com.intellij.openapi.wm.WindowManager;
import com.intellij.ui.AppIcon;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.QueryStringDecoder;
import org.jetbrains.ide.RestService;

import javax.swing.JFrame;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;

public final class GlmrBridgeService extends RestService {
    private static final String PLUGIN_ID = "dev.vlanse.glmr.bridge";
    private static final String NOTIFICATION_GROUP = "GLMR Bridge";
    private static final Logger LOG = Logger.getInstance(GlmrBridgeService.class);

    @Override
    protected String getServiceName() {
        return "glmr";
    }

    @Override
    public String execute(QueryStringDecoder urlDecoder, FullHttpRequest request, ChannelHandlerContext context) {
        String path = urlDecoder.path();
        if (path.endsWith("/ping")) {
            sendJson(request, context, HttpResponseStatus.OK, "{\"version\":" + json(version()) + "}");
            return null;
        }
        if (!path.endsWith("/mr")) {
            sendJson(request, context, HttpResponseStatus.NOT_FOUND, "{\"error\":" + json("unknown endpoint " + path) + "}");
            return null;
        }

        String projectPath = getStringParameter("project", urlDecoder);
        if (projectPath == null || projectPath.isBlank()) {
            return "Parameter 'project' is missing";
        }
        String iid = getStringParameter("iid", urlDecoder);
        if (iid == null || !iid.matches("[1-9][0-9]{0,9}")) {
            return "Parameter 'iid' must be a merge request number";
        }
        GitLabBridge.Checkout checkout = GitLabBridge.Checkout.from(getStringParameter("checkout", urlDecoder));
        if (checkout == null) {
            return "Parameter 'checkout' must be one of: none, branch, worktree";
        }

        GitLabBridge.Request mergeRequest;
        try {
            mergeRequest = GitLabBridge.request(iid, checkout);
        } catch (UnsupportedOperationException e) {
            sendJson(request, context, HttpResponseStatus.UNPROCESSABLE_ENTITY, "{\"error\":" + json(e.getMessage()) + "}");
            return null;
        }

        Project project = Projects.findOpen(projectPath);
        if (project == null) {
            return openProject(projectPath, mergeRequest, request, context);
        }
        try {
            mergeRequest.open(project, message -> warn(project, message));
        } catch (RuntimeException e) {
            LOG.warn("glmr bridge: failed to open merge request " + iid, e);
            sendJson(request, context, HttpResponseStatus.INTERNAL_SERVER_ERROR, "{\"error\":" + json(String.valueOf(e)) + "}");
            return null;
        }

        activate(project);
        sendJson(request, context, HttpResponseStatus.OK, "{\"status\":\"ok\"}");
        return null;
    }

    // the project is not open: the IDE opens it the way it does for the user, then the merge request opens in it
    private String openProject(String projectPath, GitLabBridge.Request mergeRequest, FullHttpRequest request, ChannelHandlerContext context) {
        Path directory = Projects.directory(projectPath);
        if (directory == null) {
            sendJson(request, context, HttpResponseStatus.NOT_FOUND,
                     "{\"error\":" + json("project directory not found") + ",\"project\":" + json(projectPath) + "}");
            return null;
        }
        if (!Projects.canOpen()) {
            sendJson(request, context, HttpResponseStatus.UNPROCESSABLE_ENTITY,
                     "{\"error\":" + json("unsupported IDE version: this IDE cannot open a project from the bridge") + "}");
            return null;
        }

        ApplicationManager.getApplication().invokeLater(() -> {
            Project project = open(directory);
            if (project == null) {
                return;
            }
            try {
                mergeRequest.open(project, message -> warn(project, message));
            } catch (RuntimeException e) {
                LOG.warn("glmr bridge: failed to open the merge request in the project " + directory, e);
                warn(project, "The merge request could not be opened: " + e.getMessage());
            }
            activate(project);
        }, ModalityState.defaultModalityState());
        bringToFront();
        sendJson(request, context, HttpResponseStatus.OK, "{\"status\":\"ok\",\"opening\":true}");
        return null;
    }

    private static Project open(Path directory) {
        try {
            Project project = Projects.open(directory);
            if (project == null) {
                warn(null, "The project " + directory + " was not opened, so its merge request is not shown.");
            }
            return project;
        } catch (RuntimeException e) {
            LOG.warn("glmr bridge: the project " + directory + " was not opened", e);
            warn(null, "The project " + directory + " was not opened: " + e.getMessage());
            return null;
        }
    }

    private static void activate(Project project) {
        ApplicationManager.getApplication().invokeLater(() -> {
            AppIcon.getInstance().requestAttention(project, true);
            JFrame frame = WindowManager.getInstance().getFrame(project);
            if (frame != null) {
                frame.toFront();
                frame.requestFocus();
            }
        }, ModalityState.defaultModalityState(), project.getDisposed());
        bringToFront();
    }

    // everything after the HTTP response happens on the IDE's terms, so this is the only way to reach the user from there;
    // without a project the balloon goes to whatever frame is active
    private static void warn(Project project, String message) {
        ApplicationManager.getApplication().invokeLater(() -> {
            if (project != null && project.isDisposed()) {
                return;
            }
            Notification notification = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
                    .createNotification(message, NotificationType.WARNING);
            if (project == null) {
                Notifications.Bus.notify(notification);
            } else {
                notification.notify(project);
            }
        }, ModalityState.defaultModalityState());
    }

    // a background app cannot take focus on its own on macOS, only LaunchServices can activate it
    private static void bringToFront() {
        if (!SystemInfo.isMac) {
            return;
        }
        String home = PathManager.getHomePath();
        Path app;
        try {
            app = Paths.get(home).getParent();
        } catch (InvalidPathException | NullPointerException e) {
            return;
        }
        if (app == null || !app.getFileName().toString().endsWith(".app")) {
            return;
        }
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            try {
                new ProcessBuilder("open", "-a", app.toString())
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
            } catch (IOException e) {
                LOG.warn("glmr bridge: cannot activate " + app, e);
            }
        });
    }

    private static String version() {
        IdeaPluginDescriptor plugin = PluginManagerCore.getPlugin(PluginId.getId(PLUGIN_ID));
        return plugin == null ? "" : plugin.getVersion();
    }

    private static void sendJson(FullHttpRequest request, ChannelHandlerContext context, HttpResponseStatus status, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(bytes));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=utf-8");
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
        boolean keepAlive = HttpUtil.isKeepAlive(request);
        if (keepAlive) {
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
        }
        ChannelFuture sent = context.writeAndFlush(response);
        if (!keepAlive) {
            sent.addListener(ChannelFutureListener.CLOSE);
        }
    }

    private static String json(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '<' -> sb.append("\\u003c");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }
}
