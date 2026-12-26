package com.minion.gui;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** 状态语义（对齐 DSH）：运行中转圈、提问黄点、完成绿点、失败红点；只有提问需要呼吸。 */
public class StatusDotTest {

    @Test
    public void running_usesSpinnerInsteadOfGreenDot() {
        assertTrue(StatusDot.isSpinning(true, false));
        assertNull("运行中不再使用绿点样式，由 spinner 渲染", StatusDot.stateStyleClass(true, false));
        assertFalse("运行中已有独立旋转动画，不应再启动圆点呼吸", StatusDot.animated(true, false));
    }

    @Test
    public void askPending_overridesRunning_andShowsYellow() {
        assertEquals("status-dot-asking", StatusDot.stateStyleClass(true, true));
        assertFalse("等待回答时显示黄点，不显示转圈", StatusDot.isSpinning(true, true));
        assertTrue(StatusDot.animated(true, true));
    }

    @Test
    public void askPending_withoutRunning_stillShowsYellow() {
        assertEquals("status-dot-asking", StatusDot.stateStyleClass(false, true));
        assertTrue(StatusDot.animated(false, true));
    }

    @Test
    public void completed_isGreenAndFailedIsRed() {
        assertEquals("status-dot-completed", StatusDot.stateStyleClass(false, false, false, true));
        assertEquals("status-dot-failed", StatusDot.stateStyleClass(false, false, true, true));
        assertEquals("失败优先于完成绿点", "status-dot-failed", StatusDot.stateStyleClass(false, false, true, false));
    }

    @Test
    public void idle_hasNoColorClass() {
        assertNull(StatusDot.stateStyleClass(false, false));
        assertFalse(StatusDot.isSpinning(false, false));
        assertFalse(StatusDot.animated(false, false));
    }
}
