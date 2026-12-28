package com.wangshaojie.libretv;

import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.util.Date;

public final class LibreTvApplication extends Application {
    /** 崩溃现场落盘位置：应用私有目录，不需要任何权限，卸载即清除。 */
    private static final String CRASH_FILE="crash.log";
    /**
     * 当前所在界面（page:xxx / player / detail）。
     *
     * 崩溃堆栈只说明「哪一行炸了」，说不清「用户当时在哪一屏」——
     * 而很多崩溃只在特定页面成立。多记这一行，回传日志时就能少猜一半。
     */
    static volatile String scene="";
    /**
     * 是否算「这台机器是触屏」：看最近一次手指触控的时间，超过窗口期没再摸过就不算。
     *
     * 原来这里是个一次性布尔值：只要触发过一次手指按下，就永久不再显示搜索框的
     * 「手机扫码输入」二维码，重启也不恢复。问题是有太多误判途径——带触摸屏的电视、
     * 投屏或远程控制伪造的 touch 源、某些 ROM 把鼠标事件标成 touchscreen——一旦写进去，
     * 用户只会觉得「这个功能莫名消失了」，而且没有任何办法找回来。
     *
     * 改成时间窗：一个月内摸过屏才认为在用触屏。真触屏设备的用户会持续摸，判定自然保持得住；
     * 误判过的机器过一个月自动复原。老版本只写了布尔值、没有时间戳，时间戳为 0 落在窗口外——
     * 升级后先恢复显示，等用户真去点一下屏幕再重新计时。
     */
    private static final long TOUCH_WINDOW_MS=30L*24*60*60*1000;
    /** 最近一次手指触控的时间戳（毫秒）；0 表示从没触发过 */
    private static long touchAt;
    /** 是否已从 SharedPreferences 读过 touch-at（懒加载，首次调用时读） */
    private static boolean touchLoaded;
    /** 读「这台机器是否在用触屏」：读一次就缓存在静态变量里，之后不再碰 SharedPreferences */
    static synchronized boolean touchUsed(Context context){
        if(!touchLoaded){
            touchAt=context.getSharedPreferences("libretv",Context.MODE_PRIVATE).getLong("touch-at",0L);
            touchLoaded=true;
        }
        return touchAt>0&&System.currentTimeMillis()-touchAt<TOUCH_WINDOW_MS;
    }
    /**
     * 记录一次触控操作。只认手指触摸屏的按下事件：鼠标、遥控器方向键、实体按键都不算。
     * 返回 true 表示这次触控把「非触屏」翻成了「触屏」（调用方借此立刻收起正在显示的二维码）；
     * 时间戳写入 SharedPreferences（key: touch-at），重启软件后依然有效，但只在窗口期内算数。
     */
    static synchronized boolean noteTouch(Context context,MotionEvent ev){
        if(ev==null||ev.getActionMasked()!=MotionEvent.ACTION_DOWN)return false;
        if((ev.getSource()&InputDevice.SOURCE_TOUCHSCREEN)==0)return false;
        boolean was=touchUsed(context);
        touchAt=System.currentTimeMillis();touchLoaded=true;
        // 顺手清掉老版本留下的布尔值，免得以后有人再读到它
        context.getSharedPreferences("libretv",Context.MODE_PRIVATE).edit().putLong("touch-at",touchAt).remove("touch-input").apply();
        return !was;
    }
    @Override public void onCreate(){
        super.onCreate();
        // 先装崩溃记录器，再做别的初始化 —— 越早装上，越可能记到真正的第一现场。
        recordCrashes(this);
        // 旧系统（Android 8.0 以下）的根证书库缺少部分现代 CA，装上 Mozilla 证书包补齐。
        // Android 8.0 及以上直接用系统证书库，不加载补丁。
        if(Build.VERSION.SDK_INT<26)try{TlsCompat.install(this);}
        catch(Exception e){Log.e("LibreTV-TLS","Cannot initialize legacy CA compatibility; retaining platform certificate verification",e);}
    }

    /**
     * 记录未捕获异常。
     *
     * 手机端不一定连得上 adb，闪退时拿不到 logcat，用户只能凭「闪退了」三个字描述，
     * 定位全靠猜。这里把崩溃堆栈写到应用私有目录，下次启动时由 MainActivity 弹出来，
     * 用户截图即可回传现场。
     *
     * 记录完仍然交给系统默认处理器，应用照常崩溃 —— 不能为了「不闪退」把异常吞掉，
     * 那样只会把一个明确的崩溃换成更诡异的行为。
     */
    private static void recordCrashes(Context context){
        final Thread.UncaughtExceptionHandler previous=Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
            try(PrintWriter writer=new PrintWriter(new OutputStreamWriter(new FileOutputStream(new File(context.getFilesDir(),CRASH_FILE),false),"UTF-8"))){
                writer.println(new Date().toString());
                writer.println("scene: "+(scene==null||scene.isEmpty()?"unknown":scene));
                writer.println("thread: "+thread.getName());
                writer.println(error.toString());
                for(StackTraceElement frame:error.getStackTrace())writer.println("\tat "+frame);
                Throwable cause=error.getCause();while(cause!=null){writer.println("Caused by: "+cause);for(StackTraceElement frame:cause.getStackTrace())writer.println("\tat "+frame);cause=cause.getCause();}
            }catch(Exception ignored){}
            if(previous!=null)previous.uncaughtException(thread,error);
        });
    }

    /** 读取上一次的崩溃现场；没有则返回空串。读取后现场即失效，避免反复弹。 */
    static String pendingCrash(Context context){
        File file=new File(context.getFilesDir(),CRASH_FILE);
        if(!file.exists())return "";
        StringBuilder out=new StringBuilder();
        try(java.io.BufferedReader reader=new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(file),"UTF-8"))){String line;while((line=reader.readLine())!=null)out.append(line).append('\n');}catch(Exception ignored){}
        try{file.delete();}catch(Exception ignored){}
        return out.toString().trim();
    }
}
