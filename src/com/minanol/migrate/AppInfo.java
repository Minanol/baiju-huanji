package com.minanol.migrate;

import android.graphics.drawable.Drawable;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONObject;

public class AppInfo {
    public String pkg;
    public String label;
    public Drawable icon;
    public long sizeKb = -1;   // 数据目录占用，-1 表示还在统计
    public long apkBytes = -1; // 安装包大小，-1 统计中，-2 未知
    /** 已传过：只有在双方握手且 MD5 核对一致后才为 true */
    public boolean done;
    /** 之前传过（含旧版本记录），只用于默认不勾选 */
    public boolean migrated;
    public boolean checked = false;
    /** 勾选应用后是否同时传数据：默认不勾选数据，需要手动勾选 */
    public boolean withData = false;
    public boolean hasData = true;
    /** 预置应用：系统分区内，或厂商出厂预装在 data 分区的自家应用 */
    public boolean preset = false;

    // ---- 应用「文件」：用户保存的文件目录（如 Download/QQ、Download/WeiXin）
    /** 相对 /data/media/0 的目录列表（仅非空的） */
    public List<String> userDirs = new ArrayList<>();
    /** 这些目录的总占用（KB），-1 统计中 */
    public long filesKb = -1;
    public int fileCount = 0;
    /** 用户保存的文件按类型计数：文档 / 表格 / 图片 / 视频 */
    public int docCount = 0;
    public int sheetCount = 0;
    public int imgCount = 0;
    public int vidCount = 0;
    public boolean hasFiles = false;
    /** 勾选应用后是否同时传这些文件 */
    public boolean withFiles = false;

    // ---- 文件传输：复用同一个引擎与进度展示（文件 / 文件夹都作为一个独立原子）
    public boolean isFile = false;
    public boolean isDir = false;
    /** 相对 /data/media/0 的路径，例如 "DCIM/Camera" */
    public String relPath = "";

    // ---- 统一传输队列：app / file / wifi / contact
    public String type = "app";
    /** wifi / contact 的负载（JSON） */
    public JSONObject extra;
}
