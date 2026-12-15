package com.orion.emu.winhandler;

import android.content.SharedPreferences;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;

import androidx.preference.PreferenceManager;

import com.orion.emu.XServerDisplayActivity;
import com.orion.emu.core.StringUtils;
import com.orion.emu.inputcontrols.ControlsProfile;
import com.orion.emu.inputcontrols.ExternalController;
import com.orion.emu.inputcontrols.FakeInputWriter;
import com.orion.emu.inputcontrols.GamepadState;
import com.orion.emu.inputcontrols.UnifiedInputState;
import com.orion.emu.math.Mathf;
import com.orion.emu.xserver.XServer;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.VibrationEffect;
import android.os.Vibrator;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Iterator;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class WinHandler {
    private static final short SERVER_PORT = 7947;
    private static final short CLIENT_PORT = 7946;
    public static final byte FLAG_INPUT_TYPE_XINPUT = 0x04;
    public static final byte FLAG_INPUT_TYPE_DINPUT = 0x08;
    public static final byte DEFAULT_INPUT_TYPE = FLAG_INPUT_TYPE_XINPUT;
    private DatagramSocket socket;
    private final ByteBuffer sendData = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer receiveData = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
    private final DatagramPacket sendPacket = new DatagramPacket(sendData.array(), 64);
    private final DatagramPacket receivePacket = new DatagramPacket(receiveData.array(), 64);
    private final ArrayDeque<Runnable> actions = new ArrayDeque<>();
    private boolean initReceived = false;
    private boolean running = false;
    private OnGetProcessInfoListener onGetProcessInfoListener;
    private final Map<Integer, ExternalController> controllers = new java.util.concurrent.ConcurrentHashMap<>(); // map deviceId -> controller
                                                                                  // implementation
    private InetAddress localhost;
    private byte inputType = DEFAULT_INPUT_TYPE;
    private final XServerDisplayActivity activity;
    private final List<Integer> gamepadClients = new CopyOnWriteArrayList<>();
    private SharedPreferences preferences;
    private final UnifiedInputState unifiedInputState = new UnifiedInputState();

    // Multi-controller support
    private static final int MAX_CONTROLLERS = 4;
    private static final int OSC_DEVICE_ID = -1;
    private FakeInputWriter[] writers = new FakeInputWriter[MAX_CONTROLLERS];
    private final Map<Integer, Integer> deviceToSlot = new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<Integer> usedSlots = java.util.concurrent.ConcurrentHashMap.newKeySet();
    // All evdev file writes happen on this thread, newest state wins, so touch handling never blocks on I/O
    private final android.os.HandlerThread inputThread = new android.os.HandlerThread("WinHandler-input");
    private final android.os.Handler inputHandler;
    private final java.util.concurrent.atomic.AtomicBoolean oscPending = new java.util.concurrent.atomic.AtomicBoolean();
    private final Map<Integer, java.util.concurrent.atomic.AtomicBoolean> controllerPending = new java.util.concurrent.ConcurrentHashMap<>();
    private String fakeInputBasePath;
    private LocalServerSocket vibrationServer;
    private volatile boolean vibrationRunning = false;
    private boolean[] vibrationEnabledSlots = new boolean[MAX_CONTROLLERS]; // per-slot vibration toggle

    private boolean xinputDisabled;
    private boolean xinputDisabledInitialized = false;

    private final InputManager inputManager;
    private final InputManager.InputDeviceListener inputDeviceListener;

    public WinHandler(XServerDisplayActivity activity) {
        this.activity = activity;
        inputThread.start();
        inputHandler = new android.os.Handler(inputThread.getLooper());
        this.inputManager = (InputManager) activity.getSystemService(Context.INPUT_SERVICE);
        this.inputDeviceListener = new InputManager.InputDeviceListener() {
            @Override
            public void onInputDeviceAdded(int deviceId) {
            }

            @Override
            public void onInputDeviceRemoved(int deviceId) {
                inputHandler.post(() -> releaseSlot(deviceId));
            }

            @Override
            public void onInputDeviceChanged(int deviceId) {
            }
        };
        inputManager.registerInputDeviceListener(inputDeviceListener, null);

        preferences = PreferenceManager.getDefaultSharedPreferences(activity.getBaseContext());

        // Load per-slot vibration preferences (default: enabled)
        for (int i = 0; i < MAX_CONTROLLERS; i++) {
            vibrationEnabledSlots[i] = preferences.getBoolean("vibration_slot_" + i, true);
        }
    }

    private boolean sendPacket(int port) {
        try {
            int size = sendData.position();
            if (size == 0)
                return false;
            sendPacket.setAddress(localhost);
            sendPacket.setPort(port);
            socket.send(sendPacket);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public void exec(String command) {
        command = command.trim();
        if (command.isEmpty())
            return;

        // The `split` function here should be sensitive to paths with spaces.
        // Instead of splitting, let's assume that command is directly provided in two
        // parts: filename and parameters.
        // Adjust command splitting based on whether it contains quotes.

        String filename;
        String parameters;

        if (command.contains("\"")) {
            // If the command is quoted, extract the quoted part as the filename
            int firstQuote = command.indexOf("\"");
            int lastQuote = command.lastIndexOf("\"");
            filename = command.substring(firstQuote + 1, lastQuote);
            if (lastQuote + 1 < command.length()) {
                parameters = command.substring(lastQuote + 1).trim();
            } else {
                parameters = "";
            }
        } else {
            // Standard split when no quotes
            String[] cmdList = command.split(" ", 2);
            filename = cmdList[0];
            if (cmdList.length > 1) {
                parameters = cmdList[1];
            } else {
                parameters = "";
            }
        }

        addAction(() -> {
            byte[] filenameBytes = filename.getBytes();
            byte[] parametersBytes = parameters.getBytes();

            sendData.rewind();
            sendData.put(RequestCodes.EXEC);
            sendData.putInt(filenameBytes.length + parametersBytes.length + 8);
            sendData.putInt(filenameBytes.length);
            sendData.putInt(parametersBytes.length);
            sendData.put(filenameBytes);
            sendData.put(parametersBytes);
            sendPacket(CLIENT_PORT);
        });
    }

    public void killProcess(final String processName) {
        addAction(() -> {
            sendData.rewind();
            sendData.put(RequestCodes.KILL_PROCESS);
            byte[] bytes = processName.getBytes();
            sendData.putInt(bytes.length);
            sendData.put(bytes);
            sendPacket(CLIENT_PORT);
        });
    }

    /** Cores wanted for a program once it is known which kind it is: {for others, for 32-bit programs, tries}. */
    private final Map<Integer, int[]> pendingAffinity = new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<Integer> affinityGiven = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final int AFFINITY_TRIES = 6;

    /**
     * Gives a program the cores for its kind, once. Wine does not tell Orion whether a window belongs to a 32-bit
     * program, so the process list, which does, is asked.
     */
    public void assignAffinity(int pid, int mask, int mask32) {
        if (!affinityGiven.add(pid)) return;
        pendingAffinity.put(pid, new int[]{mask, mask32, 0});
        listProcesses();
    }

    /** Takes the cores of the programs the list names; those it does not name yet are asked for again shortly. */
    private void assignPendingAffinity(int pid, boolean wow64, boolean lastOfList) {
        int[] wanted = pendingAffinity.remove(pid);
        if (wanted != null) setProcessAffinity(pid, wow64 ? wanted[1] : wanted[0]);
        if (!lastOfList) return;
        boolean again = false;
        for (Map.Entry<Integer, int[]> entry : pendingAffinity.entrySet()) {
            if (++entry.getValue()[2] < AFFINITY_TRIES) again = true;
            else if (pendingAffinity.remove(entry.getKey(), entry.getValue())) setProcessAffinity(entry.getKey(), entry.getValue()[0]);
        }
        if (again) inputHandler.postDelayed(this::listProcesses, 500);
    }

    public void listProcesses() {
        addAction(() -> {
            sendData.rewind();
            sendData.put(RequestCodes.LIST_PROCESSES);
            sendData.putInt(0);

            if (!sendPacket(CLIENT_PORT) && onGetProcessInfoListener != null) {
                onGetProcessInfoListener.onGetProcessInfo(0, 0, null);
            }
        });
    }

    public void setProcessAffinity(final String processName, final int affinityMask) {
        addAction(() -> {
            byte[] bytes = processName.getBytes();
            sendData.rewind();
            sendData.put(RequestCodes.SET_PROCESS_AFFINITY);
            sendData.putInt(9 + bytes.length);
            sendData.putInt(0);
            sendData.putInt(affinityMask);
            sendData.put((byte) bytes.length);
            sendData.put(bytes);
            sendPacket(CLIENT_PORT);
        });
    }

    public void setProcessAffinity(final int pid, final int affinityMask) {
        addAction(() -> {
            sendData.rewind();
            sendData.put(RequestCodes.SET_PROCESS_AFFINITY);
            sendData.putInt(9);
            sendData.putInt(pid);
            sendData.putInt(affinityMask);
            sendData.put((byte) 0);
            sendPacket(CLIENT_PORT);
        });
    }

    /** Relative mouse movement still waiting in the queue; moves that arrive meanwhile join it. Guarded by [actions]. */
    private MoveAction pendingMove;

    private final class MoveAction implements Runnable {
        int dx, dy;
        boolean started;

        MoveAction(int dx, int dy) {
            this.dx = dx;
            this.dy = dy;
        }

        @Override
        public void run() {
            sendData.rewind();
            sendData.put(RequestCodes.MOUSE_EVENT);
            sendData.putInt(10);
            sendData.putInt(MouseEventFlags.MOVE);
            sendData.putShort((short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, dx)));
            sendData.putShort((short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, dy)));
            sendData.putShort((short) 0);
            sendData.put((byte) 1); // cursor pos feedback
            sendPacket(CLIENT_PORT);
        }
    }

    /**
     * Moves the mouse by a distance. A fast mouse asks for more moves than the phone has time to send one by one:
     * the ones that pile up while a packet is on its way travel as a single, longer move.
     */
    public void mouseMoveRelative(int dx, int dy) {
        if (!initReceived || (dx == 0 && dy == 0))
            return;
        synchronized (actions) {
            if (pendingMove != null && !pendingMove.started) {
                pendingMove.dx += dx;
                pendingMove.dy += dy;
                return;
            }
            pendingMove = new MoveAction(dx, dy);
            actions.add(pendingMove);
            actions.notify();
        }
    }

    public void mouseEvent(int flags, int dx, int dy, int wheelDelta) {
        if (!initReceived)
            return;
        // what comes after a click or a wheel turn must not join a move that is queued before it
        synchronized (actions) {
            pendingMove = null;
        }
        addAction(() -> {
            sendData.rewind();
            sendData.put(RequestCodes.MOUSE_EVENT);
            sendData.putInt(10);
            sendData.putInt(flags);
            sendData.putShort((short) dx);
            sendData.putShort((short) dy);
            sendData.putShort((short) wheelDelta);
            sendData.put((byte) ((flags & MouseEventFlags.MOVE) != 0 ? 1 : 0)); // cursor pos feedback
            sendPacket(CLIENT_PORT);
        });
    }

    public void keyboardEvent(byte vkey, int flags) {
        if (!initReceived)
            return;
        addAction(() -> {
            sendData.rewind();
            sendData.put(RequestCodes.KEYBOARD_EVENT);
            sendData.put(vkey);
            sendData.putInt(flags);
            sendPacket(CLIENT_PORT);
        });
    }

    public void bringToFront(final String processName) {
        bringToFront(processName, 0);
    }

    public void bringToFront(final String processName, final long handle) {
        addAction(() -> {
            sendData.rewind();
            try {
                sendData.put(RequestCodes.BRING_TO_FRONT);
                byte[] bytes = processName.getBytes();
                sendData.putInt(bytes.length);
                // FIXME: Chinese and Japanese got from winhandler.exe are broken, and they
                // cause overflow.
                sendData.put(bytes);
                sendData.putLong(handle);
            } catch (java.nio.BufferOverflowException e) {
                e.printStackTrace();
                sendData.rewind();
            }
            sendPacket(CLIENT_PORT);
        });
    }

    private void addAction(Runnable action) {
        synchronized (actions) {
            actions.add(action);
            actions.notify();
        }
    }

    public OnGetProcessInfoListener getOnGetProcessInfoListener() {
        return onGetProcessInfoListener;
    }

    public void setOnGetProcessInfoListener(OnGetProcessInfoListener onGetProcessInfoListener) {
        synchronized (actions) {
            this.onGetProcessInfoListener = onGetProcessInfoListener;
        }
    }

    private void startSendThread() {
        Executors.newSingleThreadExecutor().execute(() -> {
            while (running) {
                Runnable next;
                synchronized (actions) {
                    while (running && !(initReceived && !actions.isEmpty())) {
                        try {
                            actions.wait();
                        } catch (InterruptedException e) {
                        }
                    }
                    next = running ? actions.poll() : null;
                    if (next instanceof MoveAction) ((MoveAction) next).started = true;
                }
                // sent without the lock: the thread that queues the next input never waits for a packet to leave
                if (next != null) next.run();
            }
        });
    }

    public void stop() {
        running = false;
        closeFakeInputWriter();

        if (socket != null) {
            socket.close();
            socket = null;
        }

        synchronized (actions) {
            actions.notify();
        }
    }

    public void startVibrationListener() {
        if (vibrationRunning)
            return;
        vibrationRunning = true;

        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                vibrationServer = new LocalServerSocket("orion_vibration");
                Log.d("WinHandler", "Vibration listener started on abstract socket: orion_vibration");

                while (vibrationRunning) {
                    LocalSocket client = vibrationServer.accept();
                    try {
                        java.io.InputStream is = client.getInputStream();
                        byte[] buf = new byte[8];
                        int read = is.read(buf);
                        if (read == 8) {
                            int strong = (buf[0] & 0xFF) | ((buf[1] & 0xFF) << 8);
                            int weak = (buf[2] & 0xFF) | ((buf[3] & 0xFF) << 8);
                            int durationMs = (buf[4] & 0xFF) | ((buf[5] & 0xFF) << 8);
                            int slot = (buf[6] & 0xFF) | ((buf[7] & 0xFF) << 8);
                            triggerVibration(strong, weak, durationMs, slot);
                        }
                        client.close();
                    } catch (IOException e) {
                        Log.e("WinHandler", "Vibration client error: " + e.getMessage());
                    }
                }
            } catch (IOException e) {
                if (vibrationRunning) {
                    Log.e("WinHandler", "Vibration listener error: " + e.getMessage());
                }
            }
        });
    }

    private void triggerVibration(int strong, int weak, int durationMs, int slot) {
        if (!isValidSlot(slot)) return;

        // A duration of 0 means cancel, not vibrate
        boolean shouldCancel = (durationMs == 0 && strong == 0 && weak == 0);

        Vibrator vibrator = null;
        android.os.VibratorManager vibratorManager = null;
        boolean hasMultiMotor = false;

        // Find which deviceId owns this slot
        Integer deviceId = null;
        for (Map.Entry<Integer, Integer> entry : deviceToSlot.entrySet()) {
            if (entry.getValue() == slot) {
                deviceId = entry.getKey();
                break;
            }
        }

        if (deviceId != null && deviceId.equals(OSC_DEVICE_ID)) {
            // OSC is mapped to this slot — use the phone vibrator
            vibrator = (Vibrator) activity.getSystemService(Context.VIBRATOR_SERVICE);
        } else if (deviceId != null) {
            // Physical controller
            android.view.InputDevice device = android.view.InputDevice.getDevice(deviceId);
            if (device != null) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    vibratorManager = device.getVibratorManager();
                    if (vibratorManager != null && vibratorManager.getVibratorIds().length > 1) {
                        hasMultiMotor = true;
                    }
                }

                if (!hasMultiMotor) {
                    // Use VibratorManager for single-motor on API 31+ (getVibrator() is deprecated)
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
                            && vibratorManager != null) {
                        int[] ids = vibratorManager.getVibratorIds();
                        if (ids.length > 0) {
                            vibrator = vibratorManager.getVibrator(ids[0]);
                        }
                    } else {
                        vibrator = device.getVibrator();
                    }

                    if (vibrator != null && !vibrator.hasVibrator()) vibrator = null;
                }
            }
        }

        // If vibration is disabled for this slot, cancel any active vibration and return
        if (!vibrationEnabledSlots[slot]) {
            if (hasMultiMotor && vibratorManager != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                int[] vibratorIds = vibratorManager.getVibratorIds();
                if (vibratorIds.length >= 1) vibratorManager.getVibrator(vibratorIds[0]).cancel();
                if (vibratorIds.length >= 2) vibratorManager.getVibrator(vibratorIds[1]).cancel();
            } else if (vibrator != null) {
                vibrator.cancel();
            }
            return;
        }

        if (hasMultiMotor && vibratorManager != null
                && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
        int[] vibratorIds = vibratorManager.getVibratorIds();

        if (vibratorIds.length >= 1) {
            Vibrator vStrong = vibratorManager.getVibrator(vibratorIds[0]);
            if (!shouldCancel && strong > 0) {
                int amplitude = clampAmplitude(strong);
                int duration = Math.max(1, durationMs);
                vStrong.vibrate(VibrationEffect.createOneShot(duration, amplitude));
            } else {
                vStrong.cancel();
            }
        }

        if (vibratorIds.length >= 2) {
            Vibrator vWeak = vibratorManager.getVibrator(vibratorIds[1]);
            if (!shouldCancel && weak > 0) {
                int amplitude = clampAmplitude(weak);
                int duration = Math.max(1, durationMs);
                vWeak.vibrate(VibrationEffect.createOneShot(duration, amplitude));
            } else {
                vWeak.cancel();
            }
        }
        return;
    }

    // --- Single-motor path ---
    if (vibrator == null || !vibrator.hasVibrator())
        return;

    if (!shouldCancel && (strong > 0 || weak > 0)) {
        int intensity = Math.max(strong, weak);
        int amplitude = clampAmplitude(intensity);
        int duration = Math.max(1, durationMs);

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(duration, amplitude));
        } else {
            vibrator.vibrate(duration);
        }
    } else {
        vibrator.cancel();
    }
}

/** Maps a 0–65535 intensity value to a 1–255 VibrationEffect amplitude. */
private int clampAmplitude(int value) {
    return Math.min(255, Math.max(1, (int) ((value / 65535.0f) * 255)));
}

private boolean isValidSlot(int slot) {
    return slot >= 0 && slot < MAX_CONTROLLERS;
}

public boolean isVibrationEnabledForSlot(int slot) {
    return isValidSlot(slot) && vibrationEnabledSlots[slot];
}

public void setVibrationEnabledForSlot(int slot, boolean enabled) {
    if (isValidSlot(slot)) {
        vibrationEnabledSlots[slot] = enabled;
        preferences.edit().putBoolean("vibration_slot_" + slot, enabled).apply();
    }
}

    public int getMaxControllers() {
        return MAX_CONTROLLERS;
    }

    private void handleRequest(byte requestCode, final int port) {
        switch (requestCode) {
            case RequestCodes.INIT: {
                initReceived = true;

                preferences = PreferenceManager.getDefaultSharedPreferences(activity.getBaseContext());

                if (!xinputDisabledInitialized) {
                    xinputDisabled = preferences.getBoolean("xinput_toggle", false);
                }
                synchronized (actions) {
                    actions.notify();
                }
                break;
            }

            case RequestCodes.GET_PROCESS: {
                receiveData.position(receiveData.position() + 4);
                int numProcesses = receiveData.getShort();
                int index = receiveData.getShort();
                int pid = receiveData.getInt();
                long memoryUsage = receiveData.getLong();
                int affinityMask = receiveData.getInt();
                boolean wow64Process = receiveData.get() == 1;

                byte[] bytes = new byte[32];
                receiveData.get(bytes);
                String name = StringUtils.fromANSIString(bytes);

                assignPendingAffinity(pid, wow64Process, index == numProcesses - 1);
                OnGetProcessInfoListener listener = onGetProcessInfoListener;
                if (listener != null) listener.onGetProcessInfo(index, numProcesses,
                        new ProcessInfo(pid, name, memoryUsage, affinityMask, wow64Process));
                break;
            }
            case RequestCodes.GET_GAMEPAD: {
                break;
            }
            case RequestCodes.GET_GAMEPAD_STATE: {
                break;
            }
            case RequestCodes.RELEASE_GAMEPAD: {
                // currentController = null; // No longer needed
                // Maybe clear all controllers or reset mapping?
                // For now, doing nothing is safest as mapping is sticky.
                break;
            }
            case RequestCodes.CURSOR_POS_FEEDBACK: {
                short x = receiveData.getShort();
                short y = receiveData.getShort();
                XServer xServer = activity.getXServer();
                xServer.pointer.setX(x);
                xServer.pointer.setY(y);
                activity.getXServerView().onPointerMove(x, y);
                break;
            }
            default: {
                // Handle any other request codes if needed
                break;
            }
        }
    }

    public void start() {
        try {
            localhost = InetAddress.getLocalHost();
        } catch (UnknownHostException e) {
            try {
                localhost = InetAddress.getByName("127.0.0.1");
            } catch (UnknownHostException ex) {
            }
        }

        running = true;
        startSendThread();
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                socket = new DatagramSocket(null);
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress((InetAddress) null, SERVER_PORT));

                while (running) {
                    socket.receive(receivePacket);

                    synchronized (actions) {
                        receiveData.rewind();
                        byte requestCode = receiveData.get();
                        handleRequest(requestCode, receivePacket.getPort());
                    }
                }
            } catch (IOException e) {
            }
        });
    }

    public void sendGamepadState() {
        if (oscPending.compareAndSet(false, true)) inputHandler.post(() -> { oscPending.set(false); writeOscState(); });
    }

    public void sendGamepadState(ExternalController controller) {
        if (controller == null) return;
        final int id = controller.getDeviceId();
        java.util.concurrent.atomic.AtomicBoolean pending = controllerPending.computeIfAbsent(id, k -> new java.util.concurrent.atomic.AtomicBoolean());
        if (pending.compareAndSet(false, true)) inputHandler.post(() -> { pending.set(false); writeControllerState(controller); });
    }

    private void writeOscState() {
        final ControlsProfile profile = activity.getInputControlsView().getProfile();
        if (profile == null) {
            releaseSlot(OSC_DEVICE_ID);
            return;
        }

        GamepadState gamepadState = profile.getGamepadState();

        final boolean useVirtualGamepad = profile.isVirtualGamepad()
                && activity.getInputControlsView().isShowTouchscreenControls();

        // Handle virtual gamepad (on-screen controls)
        if (useVirtualGamepad) {
            // Software Exclusivity: If virtual gamepad is active, 
            // we "mute" physical controllers by releasing their slots.
            // This prevents "Double Input" without needing Registry hacks.
            for (Integer deviceId : deviceToSlot.keySet()) {
                if (deviceId != OSC_DEVICE_ID) releaseSlot(deviceId);
            }

            int slot = assignSlot(OSC_DEVICE_ID);
            if (slot >= 0 && writers[slot] != null) {
                writers[slot].writeGamepadState(gamepadState);
            }
        } else {
            releaseSlot(OSC_DEVICE_ID);
        }
    }

    private void writeControllerState(ExternalController controller) {

        GamepadState gamepadState = controller.state;
        ControlsProfile profile = activity.getInputControlsView().getProfile();
        if (profile != null) {
            ExternalController profileController = profile.getController(controller.getDeviceId());
            if (profileController != null && profileController.getControllerBindingCount() > 0) {
                gamepadState = controller.remappedState;
            }
        }

        int slot = assignSlot(controller.getDeviceId());
        if (slot >= 0 && writers[slot] != null) {
            writers[slot].writeGamepadState(gamepadState);
        }
    }

    /**
     * Assign a slot to a device using FCFS. Sticky slots - disconnect keeps
     * reservation.
     */
    private int assignSlot(int deviceId) {
        Integer existing = deviceToSlot.get(deviceId);
        if (existing != null)
            return existing;

        for (int slot = 0; slot < MAX_CONTROLLERS; slot++) {
            if (!usedSlots.contains(slot)) {
                usedSlots.add(slot);
                deviceToSlot.put(deviceId, slot);
                if (fakeInputBasePath != null && writers[slot] == null) {
                    writers[slot] = new FakeInputWriter(fakeInputBasePath, slot);
                    writers[slot].open();
                    Log.d("WinHandler", "Assigned device " + deviceId + " to slot " + slot);
                }
                return slot;
            }
        }
        Log.w("WinHandler", "No slots available for device " + deviceId);
        return -1;
    }

    private void releaseSlot(int deviceId) {
        Integer slot = deviceToSlot.remove(deviceId);
        if (slot != null) {
            if (writers[slot] != null) {
                writers[slot].destroy();
                writers[slot] = null;
            }
            usedSlots.remove(slot);
            controllers.remove(deviceId);
            Log.d("WinHandler", "Device " + deviceId + " disconnected (or OSC disabled). Slot released: " + slot);
        }
    }

    public UnifiedInputState getUnifiedInputState() {
        return unifiedInputState;
    }

    public void setEmulationMode(UnifiedInputState.EmulationMode mode) {
        this.unifiedInputState.mode = mode;
    }

    public void setXInputDisabled(boolean disabled) {
        this.xinputDisabled = disabled;
        this.xinputDisabledInitialized = true;
        Log.d("WinHandler", "XInput Disabled set to: " + xinputDisabled);
    }

    /**
     * @param fakeInputPath Path to the fake-input directory (e.g.,
     *                      /home/xuser/fake-input)
     */
    public void setFakeInputPath(String fakeInputPath) {
        if (fakeInputPath != null && !fakeInputPath.isEmpty()) {
            this.fakeInputBasePath = fakeInputPath;
            Log.d("WinHandler", "FakeInputWriter base path set: " + fakeInputPath);
            startVibrationListener();
        }
    }

    public void closeFakeInputWriter() {
        inputHandler.removeCallbacksAndMessages(null);
        if (inputManager != null && inputDeviceListener != null) {
            inputManager.unregisterInputDeviceListener(inputDeviceListener);
        }
        for (int i = 0; i < MAX_CONTROLLERS; i++) {
            if (writers[i] != null) {
                writers[i].destroy();
                writers[i] = null;
            }
        }
        deviceToSlot.clear();
        usedSlots.clear();
        controllers.clear();
        inputThread.quitSafely();

        vibrationRunning = false;
        if (vibrationServer != null) {
            try {
                vibrationServer.close();
            } catch (IOException e) {
            }
            vibrationServer = null;
        }
    }

    private ExternalController getController(int deviceId) {
        if (controllers.containsKey(deviceId)) {
            return controllers.get(deviceId);
        }
        ExternalController controller = ExternalController.getController(deviceId);
        if (controller != null) {
            controllers.put(deviceId, controller);
        }
        return controller;
    }

    /** Tells the game that every controller is at rest, for when their releases will not reach it. */
    public void releaseControllers() {
        for (ExternalController controller : controllers.values()) {
            controller.state.clear();
            controller.remappedState.clear();
            sendGamepadState(controller);
        }
    }

    /** The same for one a control profile keeps a state of its own for, if the game has been told of it. */
    public void releaseController(int deviceId) {
        ExternalController controller = controllers.get(deviceId);
        if (controller == null) return;
        controller.state.clear();
        controller.remappedState.clear();
        sendGamepadState(controller);
    }

    public boolean onGenericMotionEvent(MotionEvent event) {
        boolean handled = false;
        ExternalController controller = getController(event.getDeviceId());

        if (controller != null) {
            handled = controller.updateStateFromMotionEvent(event);
            if (handled)
                sendGamepadState(controller);
        }
        return handled;
    }

    public boolean onKeyEvent(KeyEvent event) {
        boolean handled = false;
        ExternalController controller = getController(event.getDeviceId());

        if (controller != null && event.getRepeatCount() == 0) {
            int action = event.getAction();

            if (action == KeyEvent.ACTION_DOWN) {
                handled = controller.updateStateFromKeyEvent(event);
            } else if (action == KeyEvent.ACTION_UP) {
                handled = controller.updateStateFromKeyEvent(event);
            }

            if (handled)
                sendGamepadState(controller);
        }
        return handled;
    }

    public byte getInputType() {
        return inputType;
    }

    public void setInputType(byte inputType) {
        this.inputType = inputType;
    }

    public Map<Integer, ExternalController> getControllers() {
        return controllers;
    }

    public void execWithDelay(String command, int delaySeconds) {
        if (command == null || command.trim().isEmpty() || delaySeconds < 0)
            return;

        // Use a scheduled executor for delay
        Executors.newSingleThreadScheduledExecutor().schedule(() -> exec(command), delaySeconds, TimeUnit.SECONDS);
    }

}
