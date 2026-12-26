package com.minion.gui.session;

/** 消息区自动滚动策略（纯逻辑，归一化语义）：贴底判定与内容增长跟随；离开底部即暂停，拖回底部恢复。
 *  JavaFX 8 ScrollPane 的 vvalue 是 [0,1] 归一化比例（top = vvalue×(内容高−视口高)），vmax 恒为 1.0；
 *  贴底容差用动态 eps = screens×视口高/可滚动行程（screens 由调用方给定，当前 2.0；随内容变长而收窄，
 *  等效「距底 screens 屏」）。容差给足才能扛住单次大段增长：0.5 屏时代长工具输出/长回复一次到位
 *  就顶出容差，被判成「用户主动上滚」而永久停跟（线上实证）。 */
public class AutoScrollPolicy {

    private boolean pinned = true; // 初始视为贴底：内容未超一屏时无滚动可言
    private boolean userPaused = false;

    /** 滚动位置变化时重算贴底状态（vvalue 监听器调用）。
     *  eps：贴底容差（归一化）= screens×视口高/可滚动行程（screens 由调用方给定，MainWindow 当前 2.0）；
     *  eps >= 1（内容未超一屏）恒贴底 */
    public void sync(double vvalue, double eps) {
        if (userPaused) { pinned = false; return; }
        pinned = eps >= 1.0 || vvalue >= 1.0 - eps;
    }

    /** 用户主动向上滚：立即停止追尾，不再用两屏容差强行拉回。 */
    public void pauseForUser() {
        userPaused = true;
        pinned = false;
    }

    /** 用户自己滚回底部：恢复跟随。 */
    public void resumeFromUserAtBottom() {
        userPaused = false;
        pinned = true;
    }

    /** 用户发消息时强制贴底：新一轮回复必然跟随 */
    public void forceFollow() {
        userPaused = false;
        pinned = true;
    }

    public boolean isUserPaused() { return userPaused; }

    /** 内容增长后是否应滚动到底（贴底时 true） */
    public boolean shouldFollow() {
        return pinned;
    }
}
