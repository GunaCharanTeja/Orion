package com.orion.emu.xserver;

public interface XLock extends AutoCloseable {
    @Override
    void close();
}
