package dev.carlive;

import java.net.ConnectException;
import java.net.SocketTimeoutException;

import javax.net.ssl.SSLException;

final class WirelessErrors {
    private WirelessErrors() { }

    static String message(Throwable failure, boolean pairingStage) {
        Throwable root = failure;
        if (root instanceof ExceptionInInitializerError && root.getCause() != null) {
            root = root.getCause();
        }
        if (root instanceof AdbPairingClient.InvalidPairingCodeException) {
            return "配对码不正确，请重新查看系统显示的 6 位配对码。";
        }
        if (root instanceof ConnectException) {
            return pairingStage
                    ? "无法连接配对端口。请打开系统「使用配对码配对设备」弹窗并保持打开，确认配对端口没有填错。"
                    : "无法连接无线调试端口。请确认无线调试仍然开启，并确认连接端口与系统页面一致。";
        }
        if (root instanceof SocketTimeoutException) {
            return "连接超时，请确认系统无线调试页面或配对弹窗仍然打开，然后重试。";
        }
        if (root instanceof SSLException) {
            return "TLS 握手失败。请检查配对端口和连接端口是否填反，或重新打开配对弹窗再试。";
        }
        if (root instanceof UnsatisfiedLinkError || root instanceof NoClassDefFoundError) {
            return "本机无线配对库加载失败，请确认安装包包含当前手机架构的原生库。";
        }
        String message = root.getMessage();
        if (message != null && !message.trim().isEmpty()) return message;
        return (pairingStage ? "配对失败：" : "启动失败：") + root.getClass().getSimpleName();
    }

    static String shortMessage(Throwable failure) {
        Throwable root = failure;
        if (root instanceof ExceptionInInitializerError && root.getCause() != null) {
            root = root.getCause();
        }
        String message = root.getMessage();
        return message == null || message.trim().isEmpty()
                ? root.getClass().getSimpleName() : message;
    }
}
