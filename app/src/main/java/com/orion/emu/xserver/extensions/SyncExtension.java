package com.orion.emu.xserver.extensions;

import android.util.SparseArray;

import com.orion.emu.xconnector.XInputStream;
import com.orion.emu.xconnector.XOutputStream;
import com.orion.emu.xserver.Pixmap;
import com.orion.emu.xserver.Window;
import com.orion.emu.xserver.XClient;
import com.orion.emu.xserver.XResource;
import com.orion.emu.xserver.XResourceManager;
import com.orion.emu.xserver.XServer;
import com.orion.emu.xserver.errors.BadFence;
import com.orion.emu.xserver.errors.BadIdChoice;
import com.orion.emu.xserver.errors.BadImplementation;
import com.orion.emu.xserver.errors.BadMatch;
import com.orion.emu.xserver.errors.XRequestError;

import java.io.IOException;
import java.util.ArrayList;

public class SyncExtension implements Extension, XResourceManager.OnResourceLifecycleListener {
    public static final byte MAJOR_OPCODE = -104;
    private final SparseArray<SyncFence> fences = new SparseArray<SyncFence>();
    /** What waits for a fence to be triggered (a Present that was told to wait for the picture to be made). */
    private final SparseArray<ArrayList<Runnable>> waiters = new SparseArray<>();
    private XServer xserver;

    private static abstract class ClientOpcodes {
        private static final byte CREATE_FENCE = 14;
        private static final byte TRIGGER_FENCE = 15;
        private static final byte RESET_FENCE = 16;
        private static final byte DESTROY_FENCE = 17;
        private static final byte AWAIT_FENCE = 19;
    }
    
    private class SyncFence {
        int fenceId;
        int drawableId;
        boolean triggered;
    }
    
    public SyncExtension(XServer xserver) {
        this.xserver = xserver;
        this.xserver.pixmapManager.addOnResourceLifecycleListener(this);
        this.xserver.windowManager.addOnResourceLifecycleListener(this);
    }

    @Override
    public String getName() {
        return "SYNC";
    }

    @Override
    public byte getMajorOpcode() {
        return MAJOR_OPCODE;
    }

    @Override
    public byte getFirstErrorId() {
        return Byte.MIN_VALUE;
    }

    @Override
    public byte getFirstEventId() {
        return 0;
    }

    public void setTriggered(int id) {
        synchronized (fences) {
            if (fences.indexOfKey(id) >= 0) {
                SyncFence fence = fences.get(id);
                fence.triggered = true;
            }
        }
        releaseWaiters(id);
    }

    /** True when there is nothing to wait for: the fence is triggered, or there is no such fence. */
    public boolean isTriggered(int id) {
        synchronized (fences) {
            SyncFence fence = fences.get(id);
            return fence == null || fence.triggered;
        }
    }

    /** Runs [action] once the fence is triggered or gone, at once when it already is. It runs on the thread that triggers the fence. */
    public void whenTriggered(int id, Runnable action) {
        synchronized (fences) {
            if (!isTriggered(id)) {
                ArrayList<Runnable> list = waiters.get(id);
                if (list == null) waiters.put(id, list = new ArrayList<>());
                list.add(action);
                return;
            }
        }
        action.run();
    }

    private void releaseWaiters(int id) {
        ArrayList<Runnable> list;
        synchronized (fences) {
            list = waiters.get(id);
            waiters.remove(id);
        }
        if (list != null) for (Runnable action : list) action.run();
    }

    private void createFence(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        synchronized (fences) {
            int drawableId = inputStream.readInt();
            int id = inputStream.readInt();

            if (fences.indexOfKey(id) >= 0) throw new BadIdChoice(id);

            boolean initiallyTriggered = inputStream.readByte() == 1;
            inputStream.skip(3);
            
            SyncFence fence = new SyncFence();
            fence.drawableId = drawableId;
            fence.fenceId = id;
            fence.triggered = initiallyTriggered;
            fences.put(id, fence);
        }
    }

    private void triggerFence(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int id = inputStream.readInt();
        synchronized (fences) {
            if (fences.indexOfKey(id) < 0) throw new BadFence(id);
            SyncFence fence = fences.get(id);
            fence.triggered = true;
        }
        releaseWaiters(id);
    }

    private void resetFence(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        synchronized (fences) {
            int id = inputStream.readInt();
            if (fences.indexOfKey(id) < 0) throw new BadFence(id);

            SyncFence fence = fences.get(id);
            if (!fence.triggered) throw new BadMatch();
            
            fence.triggered = false;
        }
    }

    private void destroyFence(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int id = inputStream.readInt();
        synchronized (fences) {
            if (fences.indexOfKey(id) < 0) throw new BadFence(id);
            fences.delete(id);
        }
        releaseWaiters(id);
    }

    private void awaitFence(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        synchronized (fences) {
            int length = client.getRemainingRequestLength();
            int[] ids = new int[length / 4];
            int i = 0;

            while (length != 0) {
                ids[i++] = inputStream.readInt();
                length -= 4;
            }

            boolean anyTriggered = false;
            do {
                for (int id : ids) {
                    if (fences.indexOfKey(id) < 0) throw new BadFence(id);
                    SyncFence fence = fences.get(id);
                    anyTriggered = fence.triggered;
                    if (anyTriggered) break;
                }
            }
            while (!anyTriggered);
        }
    }
    
    @Override
    public void onFreeResource(XResource resource) {
        if (resource instanceof Pixmap) {
            Pixmap pixmap = (Pixmap) resource;
            for (int i = 0; i < fences.size(); i++) {
                int key = fences.keyAt(i);
                SyncFence fence = fences.get(key);
                if (fence.drawableId == pixmap.id)
                    fences.remove(fence.fenceId);
            }
        } else if (resource instanceof Window) {
            Window window = (Window) resource;
            for (int i = 0; i < fences.size(); i++) {
                int key = fences.keyAt(i);
                SyncFence fence = fences.get(key);
                if (fence.drawableId == window.id) 
                    fences.remove(fence.fenceId);
            }
        }
    }

    @Override
    public void handleRequest(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int opcode = client.getRequestData();
        switch (opcode) {
            case ClientOpcodes.CREATE_FENCE :
                createFence(client, inputStream, outputStream);
                break;
            case ClientOpcodes.TRIGGER_FENCE:
                triggerFence(client, inputStream, outputStream);
                break;
            case ClientOpcodes.RESET_FENCE:
                resetFence(client, inputStream, outputStream);
                break;
            case ClientOpcodes.DESTROY_FENCE:
                destroyFence(client, inputStream, outputStream);
                break;
            case ClientOpcodes.AWAIT_FENCE:
                awaitFence(client, inputStream, outputStream);
                break;
            default:
                throw new BadImplementation();
        }
    }
}
