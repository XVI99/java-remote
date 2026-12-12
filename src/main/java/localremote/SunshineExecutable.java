package localremote;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Inspects bytes only. Even Sunshine --version can write configuration, so it is never used here. */
record SunshineExecutable(Path path, long bytes, String sha256, int machine) {
    private static final long MAX_BYTES=512L*1024*1024;

    static SunshineExecutable inspect(Path selected) throws IOException {
        if(selected==null||!selected.isAbsolute()||!selected.getFileName().toString().equalsIgnoreCase("sunshine.exe"))
            throw new IOException("请选择明确的本机sunshine.exe，不接受安装器、快捷方式或PATH命令。");
        Path normalized=selected.normalize();
        if(!Files.isRegularFile(normalized,LinkOption.NOFOLLOW_LINKS)||!normalized.toRealPath().equals(normalized)
                ||normalized.toString().startsWith("\\\\"))throw new IOException("程序必须是明确的本机常规文件，不能是链接或网络共享。");
        long size=Files.size(normalized);
        if(size<256||size>MAX_BYTES)throw new IOException("程序大小不在允许范围内。");
        byte[] header;
        try(InputStream in=Files.newInputStream(normalized)){header=in.readNBytes(64);}
        if(header.length!=64||header[0]!='M'||header[1]!='Z')throw new IOException("不是Windows PE程序。");
        int pe=ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(60);
        if(pe<64||pe>size-24||pe>1024*1024)throw new IOException("PE头无效。");
        byte[] signature;
        try(InputStream in=Files.newInputStream(normalized)){in.skipNBytes(pe);signature=in.readNBytes(24);}
        if(signature.length!=24||signature[0]!='P'||signature[1]!='E'||signature[2]!=0||signature[3]!=0)
            throw new IOException("PE签名无效。");
        int machine=Short.toUnsignedInt(ByteBuffer.wrap(signature).order(ByteOrder.LITTLE_ENDIAN).getShort(4));
        if(machine!=0x8664)throw new IOException("当前集成只接受Windows x64程序。");
        return new SunshineExecutable(normalized,size,hash(normalized),machine);
    }

    void revalidate() throws IOException {
        var current=inspect(path);
        if(current.bytes!=bytes||!MessageDigest.isEqual(current.sha256.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                sha256.getBytes(java.nio.charset.StandardCharsets.US_ASCII)))throw new IOException("程序已改变，需要重新核验和本机批准。");
    }

    private static String hash(Path file) throws IOException {
        try{
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            try(InputStream in=Files.newInputStream(file)){
                byte[] buffer=new byte[64*1024];long read=0;
                for(int n;(n=in.read(buffer))!=-1;){read+=n;if(read>MAX_BYTES)throw new IOException("程序读取超限。");digest.update(buffer,0,n);}
            }
            return HexFormat.of().formatHex(digest.digest());
        }catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
}
