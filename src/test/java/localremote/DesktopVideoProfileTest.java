package localremote;

import java.util.HashMap;
import java.util.Map;

/** Policy/units and invalid request tests, no native process or networking. */
public final class DesktopVideoProfileTest {
    private static int checks;
    public static void main(String[] args){
        for(int fps:new int[]{30,60,90,144}){
            for(String quality:new String[]{"economy","clear","hd","original","auto","custom"}){
                var request=base();request.put("quality",quality);request.put("fps",(long)fps);
                if(quality.equals("custom"))request.put("bitrateMbps",17L);
                var p=DesktopVideoProfile.parse(request);
                int expected=switch(quality){case "economy"->1_500_000;case "clear"->2_000_000;case "hd"->8_000_000;
                    case "original"->30_000_000;case "auto"->4_000_000;default->17_000_000;};
                check(p.fps()==fps&&p.bitrate()==expected&&p.quality().equals(quality),"preset maps exact decimal bps and requested FPS");
                check(p.adaptive()==(quality.equals("auto")||quality.equals("economy")),"fixed vs automatic domain");
                if(p.adaptive()){
                    int[] values=quality.equals("auto")?new int[]{8_000_000,6_000_000,4_000_000,2_000_000,1_500_000}:
                            new int[]{2_000_000,1_500_000,1_000_000,750_000};
                    for(int tier=0;tier<values.length;tier++){
                        var copy=p.withTier(tier);
                        check(copy.bitrate()==values[tier]&&copy.fps()==fps,"tier changes bitrate without FPS substitution");
                        var tiered=new HashMap<String,Object>(request);tiered.put("tier",(long)tier);
                        check(DesktopVideoProfile.parse(tiered).equals(copy),"same authoritative ladder for parse and live adaptation");
                    }
                    reject(()->p.withTier(-1),"negative automatic tier");reject(()->p.withTier(values.length),"tier past range");
                }else reject(()->p.withTier(0),"fixed profile cannot use automatic API");
            }
        }
        check(DesktopVideoProfile.parse(base()).equals(DesktopVideoProfile.DEFAULT),"legacy base request defaults only to explicit old HD contract");
        for(Object invalid:new Object[]{0L,-1L,24L,29L,31L,145L,500L,"60",60.0}){
            var r=base();r.put("quality","hd");r.put("fps",invalid);reject(()->DesktopVideoProfile.parse(r),"invalid FPS rejected");
        }
        for(Object invalid:new Object[]{0L,-1L,501L,"8",2.5}){
            var r=custom(invalid);reject(()->DesktopVideoProfile.parse(r),"invalid custom number rejected");
        }
        for(long unsupported:new long[]{31,50,100,500}){
            try{DesktopVideoProfile.parse(custom(unsupported));throw new AssertionError("unsupported range silently clipped");}
            catch(DesktopVideoProfile.Unsupported expected){checks++;}
        }
        check(DesktopVideoProfile.parse(custom(1L)).bitrate()==1_000_000&&DesktopVideoProfile.parse(custom(30L)).bitrate()==30_000_000,
                "custom bounds are inclusive with decimal Mbps units");
        var tampered=base();tampered.putAll(Map.of("quality","hd","fps",30L,"bitrateMbps",1L));
        reject(()->DesktopVideoProfile.parse(tampered),"fixed preset cannot be overridden by hidden bitrate");
        var invalidTier=base();invalidTier.putAll(Map.of("quality","hd","fps",30L,"tier",1L));
        reject(()->DesktopVideoProfile.parse(invalidTier),"fixed preset cannot carry automatic tier");
        var unknown=base();unknown.putAll(Map.of("quality","lossless","fps",30L));
        reject(()->DesktopVideoProfile.parse(unknown),"no undocumented quality enum");
        reject(()->new DesktopVideoProfile("hd",30,2_000_000,0),"canonical record cannot misname rate");
        reject(()->new DesktopVideoProfile("custom",30,1_500_000,0),"custom UI accepts whole Mbps only");
        check(Integer.valueOf(2).equals(DesktopVideoProfile.LIMITS.get("protocolVersion"))
                &&Integer.valueOf(30).equals(DesktopVideoProfile.LIMITS.get("maxCustomMbps"))
                &&Integer.valueOf(500).equals(DesktopVideoProfile.LIMITS.get("productMaxCustomMbps")),
                "product aspiration and current backend ceiling are separately advertised");
        System.out.println("PASS "+checks+" bitrate/FPS policy checks (no process, capture or network)");
    }
    private static Map<String,Object> base(){return new HashMap<>(Map.of("op","start","displayGeneration",1L,"sdp","fixture"));}
    private static Map<String,Object> custom(Object value){var r=base();r.putAll(Map.of("quality","custom","fps",30L,"bitrateMbps",value));return r;}
    private static void check(boolean pass,String name){checks++;if(!pass)throw new AssertionError(name);}
    private static void reject(Runnable run,String name){try{run.run();throw new AssertionError(name);}catch(IllegalArgumentException expected){checks++;}}
}
