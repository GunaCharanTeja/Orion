package com.orion.emu.xserver.events;
import com.orion.emu.xconnector.XOutputStream;
import com.orion.emu.xconnector.XStreamLock;
import com.orion.emu.xserver.Window;
import java.io.IOException;

public class ReparentNotify extends Event {
    private Window event;
    private Window window;
    private Window parent;
    private short x;
    private short y;
    
    public ReparentNotify(Window event, Window window, Window parent, short x, short y) {
        super(21);
        this.event = event;
        this.window = window;
        this.parent = parent;
        this.x = x;
        this.y = y;
    }
    
    @Override
    public void send(short sequenceNumber, XOutputStream outputStream) throws IOException {
        try (XStreamLock lock = outputStream.lock()) {
            outputStream.writeByte(code);
            outputStream.writeByte((byte)0);
            outputStream.writeShort(sequenceNumber);
            outputStream.writeInt(event.id);
            outputStream.writeInt(window.id);
            outputStream.writeInt(parent.id);
            outputStream.writeShort(x);
            outputStream.writeShort(y);
            outputStream.writeByte((byte)(window.attributes.isOverrideRedirect() ? 1 : 0));
            outputStream.writePad(11);
        }
    }
}
