package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Per-user OS encryption for NEW managed-instance secrets. Does not read any existing app credential. */
interface SunshineSecretStore {
    byte[] protect(byte[] plain,String binding)throws IOException;
    byte[] unprotect(byte[] encrypted,String binding)throws IOException;

    static SunshineSecretStore windows(){return new Dpapi();}

    final class Dpapi implements SunshineSecretStore {
        @Override public byte[] protect(byte[] input,String binding)throws IOException{return transform(input,binding,true);}
        @Override public byte[] unprotect(byte[] input,String binding)throws IOException{return transform(input,binding,false);}
        private byte[] transform(byte[] input,String binding,boolean seal)throws IOException{
            if(!NativeDisplays.supportsPlatform())throw new IOException("秘密存储需要Windows x64当前用户DPAPI。");
            if(input==null||input.length<1||input.length>65536||binding==null||!binding.matches("[A-Za-z0-9._-]{1,100}"))
                throw new IOException("秘密存储输入无效。");
            byte[] entropy=binding.getBytes(StandardCharsets.US_ASCII);
            try(Memory source=new Memory(input.length);Memory entropyData=new Memory(entropy.length);
                Memory in=new Memory(16);Memory extra=new Memory(16);Memory out=new Memory(16)){
                source.write(0,input,0,input.length);entropyData.write(0,entropy,0,entropy.length);
                in.clear();extra.clear();out.clear();
                in.setInt(0,input.length);in.setPointer(8,source);
                extra.setInt(0,entropy.length);extra.setPointer(8,entropyData);
                int ok;
                try{
                    ok=seal?Crypt.API.CryptProtectData(in,new WString("JavaRemote Sunshine managed secret"),extra,null,null,1,out)
                           :Crypt.API.CryptUnprotectData(in,null,extra,null,null,1,out);
                }catch(RuntimeException|LinkageError unavailable){throw new IOException("DPAPI不可用。",unavailable);}
                try{
                    int length=out.getInt(0);Pointer data=out.getPointer(8);
                    if(ok==0||data==null||length<1||length>65536)throw new IOException("DPAPI未能处理当前用户秘密。");
                    return data.getByteArray(0,length);
                }finally{
                    Pointer data=out.getPointer(8);int length=out.getInt(0);
                    if(data!=null){if(length>0&&length<=65536)data.clear(length);Kernel.API.LocalFree(data);}
                    source.clear();entropyData.clear();
                }
            }finally{Arrays.fill(entropy,(byte)0);}
        }
        private interface Crypt extends StdCallLibrary {
            Crypt API=Native.load(NativeDisplays.systemDll("crypt32"),Crypt.class);
            int CryptProtectData(Pointer input,WString description,Pointer entropy,Pointer reserved,Pointer prompt,int flags,Pointer output);
            int CryptUnprotectData(Pointer input,Pointer description,Pointer entropy,Pointer reserved,Pointer prompt,int flags,Pointer output);
        }
        private interface Kernel extends StdCallLibrary {
            Kernel API=Native.load(NativeDisplays.systemDll("kernel32"),Kernel.class);
            Pointer LocalFree(Pointer memory);
        }
    }
}
