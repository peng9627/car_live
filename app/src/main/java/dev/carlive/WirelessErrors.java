package dev.carlive;

import java.io.EOFException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;

import javax.net.ssl.SSLException;

final class WirelessErrors {
    private WirelessErrors() { }

    // 反射和初始化异常可能包装实际失败原因。仅在明确拒绝密钥时撤销配对标记。
    static boolean keyRejected(Throwable failure) {
        for (int depth = 0; failure != null && depth < 8; depth++, failure = failure.getCause()) {
            if (failure instanceof AdbClient.KeyRejectedException) return true;
        }
        return false;
    }

    static String message(Throwable failure, boolean pairingStage) {
        if (keyRejected(failure)) return "系统拒绝了本机无线调试密钥，请重新配对。";
        Throwable root = failure;
        for (int depth = 0; root != null && depth < 8; depth++, root = root.getCause()) {
            String hint = hint(root, pairingStage);
            if (hint != null) return hint;
        }
        return (pairingStage ? "配对失败，" : "启动失败，") + shortMessage(failure);
    }

    private static String hint(Throwable root, boolean pairingStage) {
        if (root instanceof AdbPairingClient.InvalidPairingCodeException) {
            return "配对码不正确，请重新查看系统显示的 6 位配对码。";
        }
        if (root instanceof ConnectException) {
            return pairingStage
                    ? "无法连接配对端口。请打开系统「使用配对码配对设备」弹窗并保持打开，确认配对端口没有填错。"
                    : "无法连接无线调试端口。请确认无线调试仍然开启，并确认连接端口与系统页面一致。";
        }
        if (root instanceof SocketTimeoutException) {
            return pairingStage
                    ? "配对超时，请重新打开配对弹窗，使用新端口和配对码重试。"
                    : "连接超时，请确认无线调试仍开启，核对连接端口后重试。";
        }
        if (root instanceof SSLException) {
            return pairingStage
                    ? "TLS 握手失败，请核对配对弹窗中的端口，或重新打开弹窗再试。"
                    : "TLS 握手失败，请核对无线调试主页面的连接端口，确认行屏仍在已配对设备中。";
        }
        if (root instanceof EOFException || root instanceof SocketException) {
            return pairingStage
                    ? "配对连接已断开，请保持系统配对弹窗打开，使用当前端口和配对码重试。"
                    : "无线调试连接已断开，请确认无线调试已打开，重新发现连接端口。";
        }
        if (root instanceof UnsatisfiedLinkError || root instanceof NoClassDefFoundError) {
            return "本机无线配对库加载失败，请确认安装包包含当前手机架构的原生库。";
        }
        if (root instanceof InterruptedException) return "操作已取消。";
        return null;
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
