package localremote;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;

/** Same disk policy for every explicit path, including paths supplied without browsing first. */
final class TransferPaths {
    static final int MAX_PAGE=100, MAX_BYTES=60*1024;
    static final String UNAVAILABLE="目录或文件不可用。请选择本机固定磁盘上的普通文件夹，避开系统目录、敏感文件和链接。";
    private static final boolean WINDOWS=java.io.File.separatorChar=='\\';
    private static final Set<String> PRIVATE=Set.of(
            "windows","windows.old","winnt","program files","program files (x86)","programdata","documents and settings",
            "appdata","application data","local settings","start menu","startup","system volume information",
            "recovery","boot","efi","perflogs","msocache","config.msi","users.default","default user",
            "credentials","credential manager","keychains","secrets","private keys","ssh","gnupg","wallets",
            "ntuser.dat","ntuser.ini","sam","security","system32","syswow64","desktop.ini","autorun.inf",
            "account.dpapi","id_rsa","id_dsa","id_ecdsa","id_ed25519","known_hosts","authorized_keys",
            "login data","cookies","local state","web data","key4.db","logins.json","wallet.dat","kubeconfig",
            "passwords.txt","client_secret.json","credentials.json","secrets.json","sunshine_state.json");
    private static final Pattern SECRET=Pattern.compile(
            ".*\\.(?:pem|pfx|p12|key|ppk|jks|keystore|kdbx?|dpapi|ovpn|rdp|gpg|asc|pkcs8|mobileprovision|netrc|keychain-db)$"
                    +"|.*~[0-9]+(?:\\..*)?|(?:id_(?:rsa|dsa|ecdsa|ed25519)|private[_ -]?key|client[_ -]?secret)(?:[._ -].*)?");
    private static final Pattern PRIVATE_HEADER=Pattern.compile(
            "-----BEGIN [A-Z0-9 -]{0,40}PRIVATE KEY-----|PuTTY-User-Key-File-|-----BEGIN PGP PRIVATE KEY BLOCK-----");

    static final String RESUME="@resume", DESKTOP="@desktop";
    private TransferPaths(){}

    private interface Shell extends com.sun.jna.win32.StdCallLibrary {
        int SHGetFolderPathW(com.sun.jna.Pointer owner,int folder,com.sun.jna.Pointer token,int flags,char[] path);
    }

    // Resolve on the computer that owns the directory, including redirected Windows desktops.
    static Path desktop() {
        if(WINDOWS)try{
            var shell=com.sun.jna.Native.load(NativeDisplays.systemDll("shell32"),Shell.class);
            char[] path=new char[260];
            if(shell.SHGetFolderPathW(null,0x10,null,0,path)==0)
                return Path.of(com.sun.jna.Native.toString(path));
        }catch(RuntimeException|LinkageError ignored){}
        return Path.of(System.getProperty("user.home"),"Desktop");
    }

    static Map<String,Object> initial(String preferred,Path desktop)throws IOException {
        if(!DESKTOP.equals(preferred))try{return page(preferred,0);}
        catch(IOException|SecurityException unavailable){/* a remembered folder was moved or deleted */}
        try{return page(desktop.toString(),0);}
        catch(IOException|SecurityException unavailable){return page("",0);}
    }
    private static IOException denied(){return new IOException(UNAVAILABLE);}

    /** Reject relative, UNC, device namespaces, ADS and traversal before touching any volume. */
    static Path parse(String value)throws IOException{
        if(value==null||value.isBlank()||value.length()>4096||value.startsWith("\\")||value.startsWith("//"))throw denied();
        if(WINDOWS && (value.length()<3 || !value.substring(0,3).matches("[a-zA-Z]:[\\\\/]") || value.indexOf(':',2)>=0))
            throw denied();
        try{
            var path=Path.of(value);
            if(!path.isAbsolute() || !path.equals(path.normalize()) || path.getNameCount()>128)throw denied();
            for(Path part:path)ordinary(part.toString());
            return path;
        }catch(InvalidPathException invalid){throw denied();}
    }

    static void ordinary(String component)throws IOException{
        TransferStorage.validateFile(component);
        String lower=component.toLowerCase(Locale.ROOT);
        if(lower.startsWith(".")||lower.startsWith("$")||PRIVATE.contains(lower)||SECRET.matcher(lower).matches())
            throw denied();
    }

    static void entry(String relative)throws IOException{
        for(String part:relative.split("/",-1))ordinary(part);
    }

    static BasicFileAttributes visible(Path item)throws IOException{
        ordinary(item.getFileName().toString());
        var attrs=TransferStorage.regular(item);
        if(WINDOWS){
            int flags=(int)Files.getAttribute(item,"dos:attributes",NOFOLLOW_LINKS);
            if((flags&0x406)!=0)throw denied(); // hidden, system or any kind of reparse point
        }
        if(attrs.isRegularFile())TransferStorage.checkSingleLink(item);
        return attrs;
    }

    static Path checked(String value,boolean directory)throws IOException{
        var path=parse(value);
        if(!TransferStorage.fixedVolume(path.getRoot())||(!directory&&path.getParent()==null))throw denied();
        var cursor=path.getRoot();
        for(Path part:path){
            cursor=cursor.resolve(part);
            var attrs=visible(cursor);
            if((directory||!cursor.equals(path))&&!attrs.isDirectory())throw denied();
        }
        // Reject short-name aliases and substituted paths, even if the spelling passed the component filter.
        if(!path.toRealPath().equals(path))throw denied();
        return path;
    }

    static void checkContent(Path file)throws IOException{
        // Reject a common private-key header even if its extension was removed.
        try(var input=Channels.newInputStream(FileChannel.open(file,READ,NOFOLLOW_LINKS))){
            String prefix=new String(input.readNBytes(8192),java.nio.charset.StandardCharsets.ISO_8859_1);
            if(PRIVATE_HEADER.matcher(prefix).find())throw denied();
        }
    }

    /** Validate peers' page shape and direct-child relationships without accessing local paths. */
    static Map<String,Object> received(String value,long offset,Map<String,Object> response)throws IOException{
        if(DESKTOP.equals(value) && offset==0 && response.get("path") instanceof String resolved) value=resolved;
        var folder=value.isEmpty()?null:parse(value);
        String path=folder==null?"":folder.toString();
        String parent=folder==null||folder.getParent()==null?"":folder.getParent().toString();
        if(!path.equals(response.get("path"))||!parent.equals(response.get("parent"))||
                !Long.valueOf(offset).equals(response.get("offset"))||!(response.get("more") instanceof Boolean more)||
                !(response.get("entries") instanceof java.util.List<?> rows)||rows.size()>MAX_PAGE||more&&rows.isEmpty())
            throw denied();
        var entries=new ArrayList<Map<String,Object>>();
        var unique=new java.util.HashSet<Path>();
        for(var valueRow:rows){
            if(!(valueRow instanceof Map<?,?> row)||!(row.get("path") instanceof String text)||
                    !(row.get("name") instanceof String name)||!(row.get("directory") instanceof Boolean directory)||
                    !(row.get("size") instanceof Long size)||size<0||directory&&size!=0)throw denied();
            var item=parse(text);
            if(!unique.add(item))throw denied();
            if(folder==null){
                if(item.getParent()!=null||!directory||!name.equals(WINDOWS?text.substring(0,2):text))throw denied();
            }else if(!folder.equals(item.getParent())||!name.equals(item.getFileName().toString()))throw denied();
            entries.add(Map.of("name",name,"path",text,"directory",directory,"size",size));
        }
        return Map.of("path",path,"parent",parent,"offset",offset,"entries",entries,"more",more,"error","");
    }

    static Map<String,Object> page(String value,long offset)throws IOException{
        if(offset<0||offset>1_000_000)throw denied();
        var entries=new ArrayList<Map<String,Object>>();
        String path="",parent="";
        boolean more=false;
        if(value.isEmpty()){
            for(var root:java.nio.file.FileSystems.getDefault().getRootDirectories()){
                if(!TransferStorage.fixedVolume(root))continue;
                String text=root.toString();
                entries.add(Map.of("name",WINDOWS?text.substring(0,2):text,"path",text,"directory",true,"size",0L));
            }
            entries.subList(0,(int)Math.min(offset,entries.size())).clear();
        }else{
            var folder=checked(value,true);
            path=folder.toString();
            if(folder.getParent()!=null)parent=folder.getParent().toString();
            int length=1024+Json.stringify(path).getBytes(UTF_8).length+Json.stringify(parent).getBytes(UTF_8).length;
            long skipped=0;
            // Stream the page; never materialize an entire drive or recurse merely to browse it.
            try(var stream=Files.newDirectoryStream(folder)){
                for(Path item:stream){
                    if(Thread.currentThread().isInterrupted())throw denied();
                    if(item.getNameCount()>128||item.toString().length()>4096)continue;
                    BasicFileAttributes attrs;
                    try{attrs=visible(item);}
                    catch(IOException|SecurityException unavailable){continue;}
                    if(skipped++<offset)continue;
                    var row=Map.<String,Object>of("name",item.getFileName().toString(),"path",item.toString(),
                            "directory",attrs.isDirectory(),"size",attrs.isDirectory()?0L:attrs.size());
                    length+=1+Json.stringify(row).getBytes(UTF_8).length;
                    if(entries.size()>=MAX_PAGE||length>MAX_BYTES){more=true;break;}
                    entries.add(row);
                }
            }catch(DirectoryIteratorException invalid){throw denied();}
            if(more&&entries.isEmpty())throw denied();
        }
        return Map.of("status","ok","path",path,"parent",parent,"entries",entries,
                "offset",offset,"more",more,"error","");
    }
}
