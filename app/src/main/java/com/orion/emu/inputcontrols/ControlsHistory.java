package com.orion.emu.inputcontrols;

import java.util.ArrayList;

/**
 * What the layout editor goes back through: the layout as it stood after each change, as text, with a place that says
 * which one is showing. A change made after going back drops what lay ahead, as every editor does.
 */
public class ControlsHistory {
    private static final int MOST = 60;

    private final ArrayList<String> states = new ArrayList<>();
    private int at = -1;

    /** The layout as it is now. The same as the one showing is not a change and is not kept. */
    public void record(String state) {
        if (at >= 0 && states.get(at).equals(state)) return;
        while (states.size() > at + 1) states.remove(states.size() - 1);
        states.add(state);
        if (states.size() > MOST) states.remove(0);
        at = states.size() - 1;
    }

    public boolean canUndo() {
        return at > 0;
    }

    public boolean canRedo() {
        return at >= 0 && at < states.size() - 1;
    }

    /** The layout one change back, or null when there is none. */
    public String undo() {
        return canUndo() ? states.get(--at) : null;
    }

    public String redo() {
        return canRedo() ? states.get(++at) : null;
    }

    /** Goes back to the layout the editor was opened with, as one step that can itself be undone; null when nothing has changed. */
    public String revertToStart() {
        if (!canUndo()) return null;
        String first = states.get(0);
        record(first);
        return first;
    }

    /** How many changes lie behind, to show what undo would do. */
    public int undoSteps() {
        return Math.max(0, at);
    }
}
