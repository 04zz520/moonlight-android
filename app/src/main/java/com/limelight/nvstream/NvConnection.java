package com.limelight.nvstream;

import android.app.ActivityManager;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.RouteInfo;
import android.os.Build;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Timer;
import java.util.TimerTask;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

import org.xmlpull.v1.XmlPullParserException;

import com.limelight.LimeLog;
import com.limelight.nvstream.av.audio.AudioRenderer;
import com.limelight.nvstream.av.video.VideoDecoderRenderer;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.HostHttpResponseException;
import com.limelight.nvstream.http.HostPlatform;
import com.limelight.nvstream.http.HostMicUplinkUnavailableException;
import com.limelight.nvstream.http.LimelightCryptoProvider;
import com.limelight.nvstream.http.NvApp;
import com.limelight.nvstream.http.NvHTTP;
import com.limelight.nvstream.http.PairingManager;
import com.limelight.nvstream.input.MouseButtonPacket;
import com.limelight.nvstream.jni.MoonBridge;

public class NvConnection {
    // Context parameters
    private LimelightCryptoProvider cryptoProvider;
    private String uniqueId;
    private ConnectionContext context;
    private static final Semaphore connectionAllowed = new Semaphore(1, true);
    private static final Object nativeOwnerLock = new Object();
    private static NvConnection nativeOwner;
    private final AtomicBoolean startIssued = new AtomicBoolean();
    private final AtomicBoolean stopRequested = new AtomicBoolean();
    private final CountDownLatch stopSignal = new CountDownLatch(1);
    private final CountDownLatch cleanupComplete = new CountDownLatch(1);
    private volatile boolean hostMutationStarted;
    private final boolean isMonkey;
    private final Context appContext;
    private MicUplinkConnection micUplinkConnection;
    private String lastMicUplinkMessage;
    private boolean micUplinkUnsupported;
    private NvHTTP scaleHttp;
    private volatile boolean scaleClosed;

    public synchronized org.json.JSONObject displayScale(String deviceId, Integer percent) throws IOException {
        if (scaleClosed) throw new IOException("串流已结束");
        if (scaleHttp == null) scaleHttp = new NvHTTP(context.serverAddress, context.httpsPort, uniqueId, context.serverCert, cryptoProvider);
        return scaleHttp.displayScale(deviceId, percent);
    }

    public NvConnection(Context appContext, ComputerDetails.AddressTuple host, int httpsPort, String uniqueId, StreamConfiguration config, LimelightCryptoProvider cryptoProvider, X509Certificate serverCert)
    {
        this.appContext = appContext;
        this.cryptoProvider = cryptoProvider;
        this.uniqueId = uniqueId;

        this.context = new ConnectionContext();
        this.context.serverAddress = host;
        this.context.httpsPort = httpsPort;
        this.context.streamConfig = config;
        this.context.hostPlatform = config.getHostPlatform();
        this.context.serverCert = serverCert;

        // This is unique per connection
        this.context.riKey = generateRiAesKey();
        this.context.riKeyId = generateRiKeyId();
        this.context.connectionAttemptId = UUID.randomUUID().toString();

        this.isMonkey = ActivityManager.isUserAMonkey();
    }
    
    private static SecretKey generateRiAesKey() {
        try {
            KeyGenerator keyGen = KeyGenerator.getInstance("AES");

            // RI keys are 128 bits
            keyGen.init(128);

            return keyGen.generateKey();
        } catch (NoSuchAlgorithmException e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }
    }
    
    private static int generateRiKeyId() {
        return new SecureRandom().nextInt();
    }

    public boolean isStopRequested() {
        return stopRequested.get();
    }

    public void requestStop() {
        if (!stopRequested.compareAndSet(false, true)) return;
        context.usbIpImportHost = null;
        context.usbIpTlsToken = null;
        scaleClosed = true;
        if (micUplinkConnection != null) {
            micUplinkConnection.stop();
            micUplinkConnection = null;
        }
        stopSignal.countDown();
        interruptOwnedNative();
    }

    private void interruptOwnedNative() {
        synchronized (nativeOwnerLock) {
            if (nativeOwner == this) MoonBridge.interruptConnection();
        }
    }

    public void stop() {
        requestStop();
        if (!startIssued.get()) {
            cleanupComplete.countDown();
            return;
        }
        boolean interrupted = false;
        for (;;) {
            try {
                if (cleanupComplete.await(100, TimeUnit.MILLISECONDS)) break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
            // Native startup can clear an earlier interrupt. Keep requesting
            // cancellation until the owning worker has finished cleanup.
            interruptOwnedNative();
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    /** Return the paired launch response's USB/IP source; absent on older hosts and IPv4 sessions. */
    public String getUsbIpImportHost() {
        return context.usbIpImportHost;
    }

    public HostPlatform getHostPlatform() {
        return context.hostPlatform != null ? context.hostPlatform : HostPlatform.UNKNOWN;
    }

    public String getStarCoreVersion() {
        return context.starCoreVersion;
    }

    public int getStarCoreTouchFeedbackVersion() {
        return context.starCoreTouchFeedbackVersion;
    }

    /** Return the short-lived credential delivered only by a successful paired launch/resume response. */
    public String getUsbIpTlsToken() {
        return context.usbIpTlsToken;
    }

    public String getLastMicUplinkMessage() {
        return lastMicUplinkMessage;
    }

    public synchronized boolean isMicUplinkActive() {
        return micUplinkConnection != null;
    }

    public synchronized void stopMicUplink() {
        if (micUplinkConnection != null) {
            micUplinkConnection.stop();
            micUplinkConnection = null;
        }
        context.negotiatedMicUplinkEnabled = false;
        context.negotiatedMicPort = 0;
        context.negotiatedMicSessionId = 0;
        context.negotiatedMicCodec = null;
        context.negotiatedMicSampleRate = 0;
        context.negotiatedMicChannels = 0;
        context.negotiatedMicFrameMs = 0;
        context.negotiatedMicToken = null;
        lastMicUplinkMessage = "mic-uplink stopped";
    }

    /** Reports whether the last microphone request found an unsupported host. */
    public synchronized boolean isMicUplinkUnsupported() {
        return micUplinkUnsupported;
    }

    /** Negotiate with the host before requesting permission to capture local audio. */
    public synchronized boolean prepareMicUplink() {
        micUplinkUnsupported = false;
        try {
            NvHTTP http = new NvHTTP(context.serverAddress, context.httpsPort, uniqueId, context.serverCert, cryptoProvider);
            if (http.requestMicUplink(context)) {
                lastMicUplinkMessage = null;
                return true;
            }
            lastMicUplinkMessage = "Host did not enable mic-uplink";
        } catch (HostMicUplinkUnavailableException error) {
            micUplinkUnsupported = true;
            lastMicUplinkMessage = error.getMessage();
        } catch (Exception error) {
            lastMicUplinkMessage = "mic-uplink unavailable: " + error.getMessage();
            LimeLog.warning(lastMicUplinkMessage);
        }
        return false;
    }

    public synchronized boolean startMicUplink() {
        if (micUplinkConnection != null) {
            micUplinkUnsupported = false;
            lastMicUplinkMessage = "mic-uplink is already active";
            return true;
        }
        if (!prepareMicUplink()) {
            return false;
        }

        try {
            LimeLog.info("Starting mic-uplink with host=" + context.serverAddress.address +
                    " port=" + context.negotiatedMicPort +
                    " sessionId=" + Integer.toUnsignedString(context.negotiatedMicSessionId) +
                    " codec=" + context.negotiatedMicCodec +
                    " sampleRate=" + context.negotiatedMicSampleRate +
                    " channels=" + context.negotiatedMicChannels +
                    " frameMs=" + context.negotiatedMicFrameMs +
                    " tokenPrefix=" + tokenPrefixHex(context.negotiatedMicToken, 4));

            micUplinkConnection = new MicUplinkConnection(
                    context.serverAddress.address,
                    context.negotiatedMicPort,
                    context.negotiatedMicSessionId,
                    context.negotiatedMicToken,
                    context.negotiatedMicCodec,
                    context.negotiatedMicSampleRate,
                    context.negotiatedMicChannels,
                    context.negotiatedMicFrameMs);
            if (!micUplinkConnection.start()) {
                lastMicUplinkMessage = micUplinkConnection.getLastErrorMessage();
                LimeLog.warning("Failed to start mic-uplink: " + lastMicUplinkMessage);
                micUplinkConnection.stop();
                micUplinkConnection = null;
                return false;
            }

            lastMicUplinkMessage = "mic-uplink started";
            return true;
        }
        catch (Exception e) {
            lastMicUplinkMessage = "mic-uplink unavailable: " + e.getMessage();
            LimeLog.warning(lastMicUplinkMessage);
            if (micUplinkConnection != null) {
                micUplinkConnection.stop();
                micUplinkConnection = null;
            }
            return false;
        }
    }

    private static String tokenPrefixHex(byte[] token, int byteCount) {
        if (token == null) {
            return "null";
        }

        int count = Math.min(byteCount, token.length);
        final char[] lut = "0123456789ABCDEF".toCharArray();
        char[] chars = new char[count * 2];
        for (int i = 0; i < count; i++) {
            int value = token[i] & 0xFF;
            chars[i * 2] = lut[value >>> 4];
            chars[i * 2 + 1] = lut[value & 0x0F];
        }
        return new String(chars);
    }

    private InetAddress resolveServerAddress() throws IOException {
        // Try to find an address that works for this host
        InetAddress[] addrs = InetAddress.getAllByName(context.serverAddress.address);
        for (InetAddress addr : addrs) {
            try (Socket s = new Socket()) {
                s.setSoLinger(true, 0);
                s.connect(new InetSocketAddress(addr, context.serverAddress.port), 1000);
                return addr;
            } catch (IOException e) {
                e.printStackTrace();
            }
        }

        // If we made it here, we didn't manage to find a working address. If DNS returned any
        // address, we'll use the first available address and hope for the best.
        if (addrs.length > 0) {
            return addrs[0];
        }
        else {
            throw new IOException("No addresses found for "+context.serverAddress);
        }
    }

    private int detectServerConnectionType() {
        ConnectivityManager connMgr = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Network activeNetwork = connMgr.getActiveNetwork();
            if (activeNetwork != null) {
                NetworkCapabilities netCaps = connMgr.getNetworkCapabilities(activeNetwork);
                if (netCaps != null) {
                    if (netCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                            !netCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                        // VPNs are treated as remote connections
                        return StreamConfiguration.STREAM_CFG_REMOTE;
                    }
                    else if (netCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        // Cellular is always treated as remote to avoid any possible
                        // issues with 464XLAT or similar technologies.
                        return StreamConfiguration.STREAM_CFG_REMOTE;
                    }
                }

                // Check if the server address is on-link
                LinkProperties linkProperties = connMgr.getLinkProperties(activeNetwork);
                if (linkProperties != null) {
                    InetAddress serverAddress;
                    try {
                        serverAddress = resolveServerAddress();
                    } catch (IOException e) {
                        e.printStackTrace();

                        // We can't decide without being able to resolve the server address
                        return StreamConfiguration.STREAM_CFG_AUTO;
                    }

                    // If the address is in the NAT64 prefix, always treat it as remote
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        IpPrefix nat64Prefix = linkProperties.getNat64Prefix();
                        if (nat64Prefix != null && nat64Prefix.contains(serverAddress)) {
                            return StreamConfiguration.STREAM_CFG_REMOTE;
                        }
                    }

                    for (RouteInfo route : linkProperties.getRoutes()) {
                        // Skip non-unicast routes (which are all we get prior to Android 13)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && route.getType() != RouteInfo.RTN_UNICAST) {
                            continue;
                        }

                        // Find the first route that matches this address
                        if (route.matches(serverAddress)) {
                            // If there's no gateway, this is an on-link destination
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                // We want to use hasGateway() because getGateway() doesn't adhere
                                // to documented behavior of returning null for on-link addresses.
                                if (!route.hasGateway()) {
                                    return StreamConfiguration.STREAM_CFG_LOCAL;
                                }
                            }
                            else {
                                // getGateway() is documented to return null for on-link destinations,
                                // but it actually returns the unspecified address (0.0.0.0 or ::).
                                InetAddress gateway = route.getGateway();
                                if (gateway == null || gateway.isAnyLocalAddress()) {
                                    return StreamConfiguration.STREAM_CFG_LOCAL;
                                }
                            }

                            // We _should_ stop after the first matching route, but for some reason
                            // Android doesn't always report IPv6 routes in descending order of
                            // specificity and metric. To handle that case, we enumerate all matching
                            // routes, assuming that an on-link route will always be preferred.
                        }
                    }
                }
            }
        }
        else {
            NetworkInfo activeNetworkInfo = connMgr.getActiveNetworkInfo();
            if (activeNetworkInfo != null) {
                switch (activeNetworkInfo.getType()) {
                    case ConnectivityManager.TYPE_VPN:
                    case ConnectivityManager.TYPE_MOBILE:
                    case ConnectivityManager.TYPE_MOBILE_DUN:
                    case ConnectivityManager.TYPE_MOBILE_HIPRI:
                    case ConnectivityManager.TYPE_MOBILE_MMS:
                    case ConnectivityManager.TYPE_MOBILE_SUPL:
                    case ConnectivityManager.TYPE_WIMAX:
                        // VPNs and cellular connections are always remote connections
                        return StreamConfiguration.STREAM_CFG_REMOTE;
                }
            }
        }

        // If we can't determine the connection type, let moonlight-common-c decide.
        return StreamConfiguration.STREAM_CFG_AUTO;
    }
    
    private boolean startApp() throws XmlPullParserException, IOException
    {
        NvHTTP h = new NvHTTP(context.serverAddress, context.httpsPort, uniqueId, context.serverCert, cryptoProvider);

        String serverInfo = h.getServerInfo(true);
        context.connectionLifecycleSupported = h.supportsConnectionLifecycle(serverInfo);
        if (context.connectionLifecycleSupported) {
            if (stopRequested.get()) return false;
            h.cancelConnectionAttempt(context.connectionAttemptId, true);
            if (stopRequested.get()) return false;
            serverInfo = h.getServerInfo(true);
        }
        
        context.serverAppVersion = h.getServerVersion(serverInfo);
        if (context.serverAppVersion == null) {
            context.connListener.displayMessage("Server version malformed");
            return false;
        }

        ComputerDetails details = h.getComputerDetails(serverInfo);
        context.isNvidiaServerSoftware = details.nvidiaServer;
        context.hostPlatform = details.getHostPlatform();
        context.starCoreVersion = details.starCoreVersion;
        context.starCoreTouchFeedbackVersion = details.starCoreTouchFeedbackVersion;

        // May be missing for older servers
        context.serverGfeVersion = h.getGfeVersion(serverInfo);
                
        if (h.getPairState(serverInfo) != PairingManager.PairState.PAIRED) {
            context.connListener.displayMessage("Device not paired with computer");
            return false;
        }

        context.serverCodecModeSupport = (int)h.getServerCodecModeSupport(serverInfo);

        context.negotiatedHdr = (context.streamConfig.getSupportedVideoFormats() & MoonBridge.VIDEO_FORMAT_MASK_10BIT) != 0;
        if ((context.serverCodecModeSupport & 0x20200) == 0 && context.negotiatedHdr) {
            context.connListener.displayTransientMessage("Your PC GPU does not support streaming HDR. The stream will be SDR.");
            context.negotiatedHdr = false;
        }
        
        //
        // Decide on negotiated stream parameters now
        //
        
        // Check for a supported stream resolution
        if ((context.streamConfig.getWidth() > 4096 || context.streamConfig.getHeight() > 4096) &&
                (h.getServerCodecModeSupport(serverInfo) & 0x200) == 0 && context.isNvidiaServerSoftware) {
            context.connListener.displayMessage("Your host PC does not support streaming at resolutions above 4K.");
            return false;
        }
        else if ((context.streamConfig.getWidth() > 4096 || context.streamConfig.getHeight() > 4096) &&
                (context.streamConfig.getSupportedVideoFormats() & ~MoonBridge.VIDEO_FORMAT_MASK_H264) == 0) {
            context.connListener.displayMessage("Your streaming device must support HEVC or AV1 to stream at resolutions above 4K.");
            return false;
        }
        else if (context.streamConfig.getHeight() >= 2160 && !h.supports4K(serverInfo)) {
            // Client wants 4K but the server can't do it
            context.connListener.displayTransientMessage("You must update GeForce Experience to stream in 4K. The stream will be 1080p.");
            
            // Lower resolution to 1080p
            context.negotiatedWidth = 1920;
            context.negotiatedHeight = 1080;
        }
        else {
            // Take what the client wanted
            context.negotiatedWidth = context.streamConfig.getWidth();
            context.negotiatedHeight = context.streamConfig.getHeight();
        }

        // We will perform some connection type detection if the caller asked for it
        if (context.streamConfig.getRemote() == StreamConfiguration.STREAM_CFG_AUTO) {
            context.negotiatedRemoteStreaming = detectServerConnectionType();
            context.negotiatedPacketSize =
                    context.negotiatedRemoteStreaming == StreamConfiguration.STREAM_CFG_REMOTE ?
                            1024 : context.streamConfig.getMaxPacketSize();
        }
        else {
            context.negotiatedRemoteStreaming = context.streamConfig.getRemote();
            context.negotiatedPacketSize = context.streamConfig.getMaxPacketSize();
        }
        
        //
        // Video stream format will be decided during the RTSP handshake
        //
        
        NvApp app = context.streamConfig.getApp();
        
        // If the client did not provide an exact app ID, do a lookup with the applist
        if (!context.streamConfig.getApp().isInitialized()) {
            LimeLog.info("Using deprecated app lookup method - Please specify an app ID in your StreamConfiguration instead");
            app = h.getAppByName(context.streamConfig.getApp().getAppName());
            if (app == null) {
                context.connListener.displayMessage("The app " + context.streamConfig.getApp().getAppName() + " is not in GFE app list");
                return false;
            }
        }
        
        // If there's a game running, resume it
        if (h.getCurrentGame(serverInfo) != 0) {
            try {
                if (h.getCurrentGame(serverInfo) == app.getAppId()) {
                    if (stopRequested.get()) return false;
                    hostMutationStarted = true;
                    if (!h.launchApp(context, "resume", app.getAppId(), context.negotiatedHdr)) {
                        context.connListener.displayMessage("Failed to resume existing session");
                        return false;
                    }
                } else {
                    return quitAndLaunch(h, context);
                }
            } catch (HostHttpResponseException e) {
                if (e.getErrorCode() == 470) {
                    // This is the error you get when you try to resume a session that's not yours.
                    // Because this is fairly common, we'll display a more detailed message.
                    context.connListener.displayMessage("This session wasn't started by this device," +
                            " so it cannot be resumed. End streaming on the original " +
                            "device or the PC itself and try again. (Error code: "+e.getErrorCode()+")");
                    return false;
                }
                else if (e.getErrorCode() == 525) {
                    context.connListener.displayMessage("The application is minimized. Resume it on the PC manually or " +
                            "quit the session and start streaming again.");
                    return false;
                } else {
                    throw e;
                }
            }
            
            LimeLog.info("Resumed existing game session");
            return true;
        }
        else {
            return launchNotRunningApp(h, context);
        }
    }

    protected boolean quitAndLaunch(NvHTTP h, ConnectionContext context) throws IOException,
            XmlPullParserException {
        try {
            if (stopRequested.get()) return false;
            if (!h.quitApp(true)) {
                context.connListener.displayMessage("Failed to quit previous session! You must quit it manually");
                return false;
            } 
        } catch (HostHttpResponseException e) {
            if (e.getErrorCode() == 599) {
                context.connListener.displayMessage("This session wasn't started by this device," +
                        " so it cannot be quit. End streaming on the original " +
                        "device or the PC itself. (Error code: "+e.getErrorCode()+")");
                return false;
            }
            else {
                throw e;
            }
        }

        return launchNotRunningApp(h, context);
    }
    
    private boolean launchNotRunningApp(NvHTTP h, ConnectionContext context)
            throws IOException, XmlPullParserException {
        // Launch the app since it's not running
        if (stopRequested.get()) return false;
        hostMutationStarted = true;
        if (!h.launchApp(context, "launch", context.streamConfig.getApp().getAppId(), context.negotiatedHdr)) {
            context.connListener.displayMessage("Failed to launch application");
            return false;
        }
        
        LimeLog.info("Launched new game session");
        
        return true;
    }

    public void start(final AudioRenderer audioRenderer, final VideoDecoderRenderer videoDecoderRenderer, final NvConnectionListener connectionListener)
    {
        if (stopRequested.get() || !startIssued.compareAndSet(false, true)) return;
        new Thread(() -> {
            boolean ownsPermit = false;
            boolean bridgeSetup = false;
            boolean nativeStarted = false;
            String appName = context.streamConfig.getApp().getAppName();
            try {
                context.connListener = connectionListener;
                context.videoCapabilities = videoDecoderRenderer.getCapabilities();
                if (stopRequested.get()) return;
                connectionListener.stageStarting(appName);

                // Hold the permit from the first host mutation through native
                // teardown and host display recovery. A new page cannot race
                // the previous page's /launch or VDD restore.
                while (!stopRequested.get()) {
                    if (connectionAllowed.tryAcquire(100, TimeUnit.MILLISECONDS)) {
                        ownsPermit = true;
                        break;
                    }
                }
                if (!ownsPermit || stopRequested.get()) return;

                String quitKey = com.limelight.utils.ServerHelper.quitHostKey(context.serverCert, context.serverAddress);
                boolean waitingForQuit = QuitTracker.isPending(quitKey);
                if (waitingForQuit) connectionListener.stageStarting("正在结束上次串流…");
                QuitTracker.await(quitKey);
                if (stopRequested.get()) return;
                if (waitingForQuit) connectionListener.stageStarting(appName);
                if (!startApp()) {
                    if (!stopRequested.get()) connectionListener.stageFailed(appName, 0, 0);
                    return;
                }
                if (stopRequested.get()) return;
                connectionListener.stageComplete(appName);

                ByteBuffer ib = ByteBuffer.allocate(16);
                ib.putInt(context.riKeyId);
                synchronized (MoonBridge.class) {
                    if (stopRequested.get()) return;
                    synchronized (nativeOwnerLock) { nativeOwner = this; }
                    MoonBridge.setupBridge(videoDecoderRenderer, audioRenderer, connectionListener);
                    bridgeSetup = true;
                    if (stopRequested.get()) return;
                    int ret = MoonBridge.startConnection(context.serverAddress.address,
                            context.serverAppVersion, context.serverGfeVersion, context.rtspSessionUrl,
                            context.serverCodecModeSupport,
                            context.negotiatedWidth, context.negotiatedHeight,
                            context.streamConfig.getRefreshRate(), context.streamConfig.getBitrate(),
                            context.negotiatedPacketSize, context.negotiatedRemoteStreaming,
                            context.streamConfig.getAudioConfiguration().toInt(),
                            context.streamConfig.getSupportedVideoFormats(),
                            context.streamConfig.getClientRefreshRateX100(),
                            context.riKey.getEncoded(), ib.array(),
                            context.videoCapabilities,
                            context.streamConfig.getColorSpace(),
                            context.streamConfig.getColorRange(),
                            context.streamConfig.getControlStreamRttToleranceMs());
                    if (ret != 0) return;
                    nativeStarted = true;
                }
                stopSignal.await();
            } catch (HostHttpResponseException e) {
                if (!stopRequested.get()) {
                    connectionListener.displayMessage(e.getMessage());
                    connectionListener.stageFailed(appName, 0, e.getErrorCode());
                }
            } catch (XmlPullParserException | IOException e) {
                if (!stopRequested.get()) {
                    connectionListener.displayMessage(e.getMessage());
                    connectionListener.stageFailed(appName, MoonBridge.ML_PORT_FLAG_TCP_47984 | MoonBridge.ML_PORT_FLAG_TCP_47989, 0);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (!stopRequested.get()) connectionListener.stageFailed(appName, 0, 0);
            } catch (RuntimeException e) {
                LimeLog.severe("Connection worker failed: " + e);
                if (!stopRequested.get()) connectionListener.stageFailed(appName, 0, 0);
            } finally {
                try {
                    if (bridgeSetup) {
                        synchronized (MoonBridge.class) {
                            if (nativeStarted) MoonBridge.stopConnection();
                            MoonBridge.cleanupBridge();
                        }
                    }
                } catch (RuntimeException e) {
                    LimeLog.severe("Native connection cleanup failed: " + e);
                } finally {
                    synchronized (nativeOwnerLock) {
                        if (nativeOwner == this) nativeOwner = null;
                    }
                }
                if (ownsPermit) {
                    try {
                        if (hostMutationStarted && context.connectionLifecycleSupported) {
                            NvHTTP cleanupHttp = new NvHTTP(context.serverAddress, context.httpsPort,
                                    uniqueId, context.serverCert, cryptoProvider);
                            cleanupHttp.cancelConnectionAttempt(context.connectionAttemptId, false);
                        }
                    } catch (IOException | XmlPullParserException e) {
                        LimeLog.warning("Host connection cleanup failed: " + e);
                    } finally {
                        connectionAllowed.release();
                    }
                }
                cleanupComplete.countDown();
            }
        }, "MoonlightConnection").start();
    }
    
    public void sendMouseMove(final short deltaX, final short deltaY)
    {
        LimeLog.info("sendMousePosition==1-"+deltaX+","+deltaY);

        if (!isMonkey) {
            MoonBridge.sendMouseMove(deltaX, deltaY);
        }
    }

    public void sendMousePosition(short x, short y, short referenceWidth, short referenceHeight)
    {
        if (!isMonkey) {
            MoonBridge.sendMousePosition(x, y, referenceWidth, referenceHeight);
        }
    }

    public void sendMouseMoveAsMousePosition(short deltaX, short deltaY, short referenceWidth, short referenceHeight)
    {
        LimeLog.info("sendMousePosition==3-"+deltaX);

        if (!isMonkey) {
            MoonBridge.sendMouseMoveAsMousePosition(deltaX, deltaY, referenceWidth, referenceHeight);
        }
    }

    public void sendMouseButtonDown(final byte mouseButton)
    {
        LimeLog.info("sendMousePosition==4");
        if (!isMonkey) {
            MoonBridge.sendMouseButton(MouseButtonPacket.PRESS_EVENT, mouseButton);
        }
    }
    
    public void sendMouseButtonUp(final byte mouseButton)
    {
        LimeLog.info("sendMousePosition==5");
        if (!isMonkey) {
            MoonBridge.sendMouseButton(MouseButtonPacket.RELEASE_EVENT, mouseButton);
        }
    }
    
    public void sendControllerInput(final short controllerNumber,
            final short activeGamepadMask, final int buttonFlags,
            final byte leftTrigger, final byte rightTrigger,
            final short leftStickX, final short leftStickY,
            final short rightStickX, final short rightStickY)
    {
        if (!isMonkey) {
            MoonBridge.sendMultiControllerInput(controllerNumber, activeGamepadMask, buttonFlags,
                    leftTrigger, rightTrigger, leftStickX, leftStickY, rightStickX, rightStickY);
        }
    }

    public void sendKeyboardInput(final short keyMap, final byte keyDirection, final byte modifier, final byte flags) {
        if (!isMonkey) {
            MoonBridge.sendKeyboardInput(keyMap, keyDirection, modifier, flags);
        }
    }
    
    public void sendMouseScroll(final byte scrollClicks) {
        if (!isMonkey) {
            MoonBridge.sendMouseHighResScroll((short)(scrollClicks * 120)); // WHEEL_DELTA
        }
    }

    public void sendMouseHScroll(final byte scrollClicks) {
        if (!isMonkey) {
            MoonBridge.sendMouseHighResHScroll((short)(scrollClicks * 120)); // WHEEL_DELTA
        }
    }

    public void sendMouseHighResScroll(final short scrollAmount) {
        if (!isMonkey) {
            MoonBridge.sendMouseHighResScroll(scrollAmount);
        }
    }

    public void sendMouseHighResHScroll(final short scrollAmount) {
        if (!isMonkey) {
            MoonBridge.sendMouseHighResHScroll(scrollAmount);
        }
    }

    public int sendTouchEvent(byte eventType, int pointerId, float x, float y, float pressureOrDistance,
                              float contactAreaMajor, float contactAreaMinor, short rotation) {
        if (!isMonkey) {
            return MoonBridge.sendTouchEvent(eventType, pointerId, x, y, pressureOrDistance,
                    contactAreaMajor, contactAreaMinor, rotation);
        }
        else {
            return MoonBridge.LI_ERR_UNSUPPORTED;
        }
    }

    public int sendPenEvent(byte eventType, byte toolType, byte penButtons, float x, float y,
                            float pressureOrDistance, float contactAreaMajor, float contactAreaMinor,
                            short rotation, byte tilt) {
        if (!isMonkey) {
            return MoonBridge.sendPenEvent(eventType, toolType, penButtons, x, y, pressureOrDistance,
                    contactAreaMajor, contactAreaMinor, rotation, tilt);
        }
        else {
            return MoonBridge.LI_ERR_UNSUPPORTED;
        }
    }

    public int sendControllerArrivalEvent(byte controllerNumber, short activeGamepadMask, byte type,
                                          int supportedButtonFlags, short capabilities) {
        return MoonBridge.sendControllerArrivalEvent(controllerNumber, activeGamepadMask, type, supportedButtonFlags, capabilities);
    }

    public void cancelPendingControllerArrivalEvent(byte controllerNumber) {
        MoonBridge.cancelPendingControllerArrivalEvent(controllerNumber);
    }

    public int sendControllerTouchEvent(byte controllerNumber, byte eventType, int pointerId,
                                        float x, float y, float pressure) {
        if (!isMonkey) {
            return MoonBridge.sendControllerTouchEvent(controllerNumber, eventType, pointerId, x, y, pressure);
        }
        else {
            return MoonBridge.LI_ERR_UNSUPPORTED;
        }
    }

    public int sendControllerMotionEvent(byte controllerNumber, byte motionType,
                                         float x, float y, float z) {
        if (!isMonkey) {
            return MoonBridge.sendControllerMotionEvent(controllerNumber, motionType, x, y, z);
        }
        else {
            return MoonBridge.LI_ERR_UNSUPPORTED;
        }
    }

    public void sendControllerBatteryEvent(byte controllerNumber, byte batteryState, byte batteryPercentage) {
        MoonBridge.sendControllerBatteryEvent(controllerNumber, batteryState, batteryPercentage);
    }

    public void sendUtf8Text(final String text) {
        if (!isMonkey) {
            MoonBridge.sendUtf8Text(text);
        }
    }

    public static String findExternalAddressForMdns(String stunHostname, int stunPort) {
        return MoonBridge.findExternalAddressIP4(stunHostname, stunPort);
    }
}
