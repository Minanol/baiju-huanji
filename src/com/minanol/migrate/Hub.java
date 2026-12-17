package com.minanol.migrate;

/** 会话中的引擎持有者：界面被销毁/重建时，后台传输不中断，重新打开后可直接挂回界面。 */
public class Hub {
    public static SenderEngine sender;
    public static ReceiverEngine receiver;
    public static NetAgent net;
    /** 当前发送端会话是否是「文件传输」界面 */
    public static boolean senderFileMode = false;
    public static int senderTab = 0;
}
