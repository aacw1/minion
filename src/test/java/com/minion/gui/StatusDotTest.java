package com.minion.gui;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** 状态点映射：等待回答黄点优先于运行中绿点，空闲无样式类且不播放动画 */
public class StatusDotTest {

    @Test
    public void running_only_showsGreen() {
        assertEquals("status-dot-running", StatusDot.stateStyleClass(true, false));
    }

    @Test
    public void askPending_overridesRunning_andShowsYellow() {
        assertEquals("status-dot-asking", StatusDot.stateStyleClass(true, true));
    }

    @Test
    public void askPending_withoutRunning_stillShowsYellow() {
        assertEquals("status-dot-asking", StatusDot.stateStyleClass(false, true));
    }

    @Test
    public void idle_hasNoColorClass() {
        assertNull(StatusDot.stateStyleClass(false, false));
    }

    @Test
    public void activeStates_animate_butIdleDoesNot() {
        assertTrue(StatusDot.animated(true, false));
        assertTrue(StatusDot.animated(false, true));
        assertTrue(StatusDot.animated(true, true));
        assertFalse(StatusDot.animated(false, false));
    }
}
