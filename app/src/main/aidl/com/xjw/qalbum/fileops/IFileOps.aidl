// 特权文件操作接口。实现为 FileOpsImpl，运行在 Root 进程或 Shizuku 的 shell 进程。
// 一次 binder 调用不能超过 1 MB：很长的结果写进管道或分页，批量调用由调用方分块。
package com.xjw.qalbum.fileops;

interface IFileOps {
    // Shizuku 约定的编号，用来通知进程退出
    void destroy() = 16777114;

    // 并行列出 dirs 各自的子目录（directories 为真）或普通文件，按顺序写进 output，格式见 DirListingCodec
    void listDirs(in String[] dirs, boolean directories, in ParcelFileDescriptor output) = 1;

    // 读取每个文件的前 n 字节，格式见 HeaderBatchCodec
    byte[] readHeaders(in String[] paths, int n) = 3;

    // 删除文件，结果与 paths 一一对应；本就不存在也算成功
    boolean[] deleteFiles(in String[] paths) = 4;

    // 只读打开文件，读不了时为 null
    @nullable ParcelFileDescriptor openRead(String path) = 5;

    // QQ 来源的只读接口，仅 Root；只能访问三个数据库及其 WAL
    String qqAccountCatalog(int userId) = 6;
    String qqDatabaseState(int userId, String account) = 7;
    ParcelFileDescriptor openQqDatabaseRead(int userId, String account, String name) = 8;

    // 文件状态：S|大小|修改时间|stamp，M 不存在，E 读不到，O 不是普通文件
    String[] statFiles(in String[] paths) = 9;
    // 核对 stamp 后移动或删除；状态变了、是符号链接或目标已存在时拒绝
    boolean[] moveFilesChecked(in String[] sources, in String[] targets, in String[] stamps) = 10;
    boolean[] deleteFilesChecked(in String[] paths, in String[] stamps) = 11;

    // 并行认图片，每个路径三个 int：格式（ImageType 的序号，-1 不是图片，-2 读不了）、宽、高
    int[] probeImages(in String[] paths) = 12;
    // 替换原图：核对 stamp，backup 非空时先备份，再把 content 写成临时文件、改名覆盖，修改时间设为 mtimeMs。
    // 返回 0 成功，1 文件已变，2 没有权限，3 读写失败，5 存储空间不足
    int replaceFileChecked(String target, in ParcelFileDescriptor content, String backup, String stamp, long mtimeMs) = 13;
    // 还原原图：stamp 非空时核对 target，为空时要求它不存在；成功后删除 backup。返回码同上，4 备份不存在
    int restoreFileChecked(String backup, String target, String stamp, long mtimeMs) = 14;
    // 从回收站送回，target 必须不存在；属主与权限同所在目录，修改时间设为 mtimeMs。返回码同上
    int writeFileChecked(String target, in ParcelFileDescriptor content, long mtimeMs) = 15;

    // 读取 QQ 数据库期间暂停它的 checkpoint，仅 Root，不写任何内容（见 WalCheckpointPin）。
    // 返回句柄（大于 0，10 分钟后自动释放），0 不需要，-1 QQ 一直占着锁，-2 出错
    int pinQqDatabase(int userId, String account, String name) = 17;
    void unpinQqDatabase(int handle) = 18;

    // 每个路径三个 long：状态（1 有，0 没有，-1 没有权限，-2 出错）、文件数、字节数。不跟随符号链接
    long[] pathStats(in String[] paths) = 19;
    // dir 下占用最大的 limit 项："D|文件数|字节数|名字" 或 "F|1|字节数|名字"
    String[] largestChildren(String dir, int limit) = 20;
    // 清空 QQ 的缓存目录，保留目录本身，只接受 QqCacheTargets 登记的。每个路径三个 long：删掉的文件数、字节数、
    // 没删掉的项数；不允许时为 -1
    long[] clearQqCache(in String[] paths) = 21;

    // 递归列出 root 下的普通文件，每项 "大小|修改时间|相对路径"，按路径排序分页，末尾的 "+" 表示还有下一页。
    // 有目录读不了时多一项 "!errno||root"，没列到的不能当成已删除
    String[] walkFiles(String root, int offset, int limit) = 22;

    // 每个 (dirs[i], prefixes[i]) 列出以前缀开头的文件，每项 "i|名字|状态"；目录读不出时为 "i||M"（不存在）或 "i||E"
    String[] findFiles(in String[] dirs, in String[] prefixes) = 23;
    // 让其他应用目录里的文件能改名移进回收站目录 dir，仅 Root。返回 1 已处理，0 不支持，-1 失败
    int allowRenameInto(String dir) = 24;

    // 强制停止 QQ，仅 Root。返回 1 已停止，0 没有在运行，-1 停不下来
    int forceStopQq(int userId) = 25;
}
