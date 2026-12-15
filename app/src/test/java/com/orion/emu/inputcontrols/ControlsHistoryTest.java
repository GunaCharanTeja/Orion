package com.orion.emu.inputcontrols;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ControlsHistoryTest {
    @Test
    public void startsWithNothingToUndoOrRedo() {
        ControlsHistory h = new ControlsHistory();
        assertFalse(h.canUndo());
        assertFalse(h.canRedo());
        assertNull(h.undo());
        h.record("a");
        assertFalse(h.canUndo());
    }

    @Test
    public void undoAndRedoWalkTheChanges() {
        ControlsHistory h = new ControlsHistory();
        h.record("a"); h.record("b"); h.record("c");
        assertEquals("b", h.undo());
        assertEquals("a", h.undo());
        assertNull(h.undo());
        assertEquals("b", h.redo());
        assertEquals("c", h.redo());
        assertNull(h.redo());
    }

    @Test
    public void theSameLayoutIsNotAChange() {
        ControlsHistory h = new ControlsHistory();
        h.record("a"); h.record("a"); h.record("a");
        assertFalse(h.canUndo());
        h.record("b"); h.record("b");
        assertEquals(1, h.undoSteps());
    }

    @Test
    public void aNewChangeAfterUndoDropsWhatLayAhead() {
        ControlsHistory h = new ControlsHistory();
        h.record("a"); h.record("b"); h.record("c");
        h.undo(); h.undo();
        h.record("x");
        assertFalse(h.canRedo());
        assertEquals("a", h.undo());
    }

    @Test
    public void revertGoesToTheStartAndCanBeUndone() {
        ControlsHistory h = new ControlsHistory();
        h.record("a"); h.record("b"); h.record("c");
        assertEquals("a", h.revertToStart());
        assertEquals("c", h.undo());
        ControlsHistory none = new ControlsHistory();
        none.record("a");
        assertNull(none.revertToStart());
    }

    @Test
    public void onlyTheLastSixtyAreKept() {
        ControlsHistory h = new ControlsHistory();
        for (int i = 0; i < 100; i++) h.record("s" + i);
        assertEquals(59, h.undoSteps());
        String last = null;
        for (String s = h.undo(); s != null; s = h.undo()) last = s;
        assertEquals("s40", last);
        assertTrue(h.canRedo());
    }
}
