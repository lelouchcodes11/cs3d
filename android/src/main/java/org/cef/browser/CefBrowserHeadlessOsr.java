package org.cef.browser;

import org.cef.CefBrowserSettings;
import org.cef.CefClient;
import org.cef.callback.CefDragData;
import org.cef.handler.CefRenderHandler;
import org.cef.handler.CefScreenInfo;

import java.awt.Component;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Canvas-free off-screen (OSR) CefBrowser for headless execution.
 * Unlike {@link CefBrowserOsr}, this never instantiates an AWT/JOGL {@code GLCanvas}
 * or {@code DropTarget}, so it works safely when {@code java.awt.headless=true} and no
 * X11/Wayland display server is available.
 */
public class CefBrowserHeadlessOsr extends CefBrowser_N implements CefRenderHandler {
    private final boolean isTransparent;
    private final Rectangle viewRect;

    public CefBrowserHeadlessOsr(CefClient client, String url) {
        this(client, url, false, null, null, null, null, 1280, 720);
    }

    public CefBrowserHeadlessOsr(
            CefClient client,
            String url,
            boolean isTransparent,
            CefRequestContext context,
            CefBrowserSettings settings,
            int width,
            int height
    ) {
        this(client, url, isTransparent, context, null, null, settings, width, height);
    }

    private CefBrowserHeadlessOsr(
            CefClient client,
            String url,
            boolean isTransparent,
            CefRequestContext context,
            CefBrowser_N parent,
            Point inspectAt,
            CefBrowserSettings settings,
            int width,
            int height
    ) {
        super(client, url, context, parent, inspectAt, settings);
        this.isTransparent = isTransparent;
        this.viewRect = new Rectangle(0, 0, Math.max(1, width), Math.max(1, height));
    }

    @Override
    public void createImmediately() {
        if (getNativeRef("CefBrowser") == 0L) {
            CefBrowser_N parent = getParentBrowser();
            if (parent != null) {
                createDevTools(parent, getClient(), 0L, true, isTransparent, null, getInspectAt());
            } else {
                createBrowser(getClient(), 0L, getUrl(), true, isTransparent, null, getRequestContext());
            }
        }
    }

    @Override
    public Component getUIComponent() {
        return null;
    }

    @Override
    public CefRenderHandler getRenderHandler() {
        return this;
    }

    @Override
    protected CefBrowser_N createDevToolsBrowser(
            CefClient client,
            String url,
            CefRequestContext context,
            CefBrowser_N parent,
            Point inspectAt
    ) {
        return new CefBrowserHeadlessOsr(
                client,
                url,
                isTransparent,
                context,
                parent,
                inspectAt,
                null,
                viewRect.width,
                viewRect.height
        );
    }

    @Override
    public Rectangle getViewRect(CefBrowser browser) {
        return new Rectangle(viewRect);
    }

    @Override
    public boolean getScreenInfo(CefBrowser browser, CefScreenInfo screenInfo) {
        if (screenInfo == null) return false;
        Rectangle rect = new Rectangle(viewRect);
        screenInfo.Set(1.0, 32, 8, false, rect, rect);
        return true;
    }

    @Override
    public Point getScreenPoint(CefBrowser browser, Point viewPoint) {
        return viewPoint != null ? new Point(viewPoint.x, viewPoint.y) : new Point(0, 0);
    }

    @Override
    public void onPopupShow(CefBrowser browser, boolean show) {}

    @Override
    public void onPopupSize(CefBrowser browser, Rectangle size) {}

    @Override
    public void onPaint(
            CefBrowser browser,
            boolean popup,
            Rectangle[] dirtyRects,
            ByteBuffer buffer,
            int width,
            int height
    ) {}

    @Override
    public void addOnPaintListener(Consumer<CefPaintEvent> listener) {}

    @Override
    public void setOnPaintListener(Consumer<CefPaintEvent> listener) {}

    @Override
    public void removeOnPaintListener(Consumer<CefPaintEvent> listener) {}

    @Override
    public boolean onCursorChange(CefBrowser browser, int cursorType) {
        return false;
    }

    @Override
    public boolean startDragging(CefBrowser browser, CefDragData dragData, int mask, int x, int y) {
        return false;
    }

    @Override
    public void updateDragCursor(CefBrowser browser, int operation) {}

    @Override
    public CompletableFuture<BufferedImage> createScreenshot(boolean nativeResolution) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("Headless OSR browser has no surface"));
    }
}
