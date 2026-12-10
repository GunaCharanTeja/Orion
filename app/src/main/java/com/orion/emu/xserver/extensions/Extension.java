package com.orion.emu.xserver.extensions;

import com.orion.emu.xconnector.XInputStream;
import com.orion.emu.xconnector.XOutputStream;
import com.orion.emu.xserver.XClient;
import com.orion.emu.xserver.errors.XRequestError;

import java.io.IOException;

public interface Extension {
    String getName();

    byte getMajorOpcode();

    byte getFirstErrorId();

    byte getFirstEventId();

    void handleRequest(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError;
}
