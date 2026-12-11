package localremote;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Requests and policy ceilings, never measurements or guarantees of receiving capability. */
record DesktopVideoProfile(String quality, int fps, int bitrate, int tier) {
    static final int PRODUCT_MAX_CUSTOM_MBPS=500, PREVIEW_MAX_CUSTOM_MBPS=30;
    static final int PREVIEW_MAX_BITRATE=PREVIEW_MAX_CUSTOM_MBPS*1_000_000;
    static final Set<Integer> FRAME_RATES=Set.of(30,60,90,144);
    private static final Set<String> BASIC=Set.of("op","displayGeneration","sdp");
    // Descending so tier + 1 always lowers bitrate without changing FPS or geometry.
    private static final List<Integer> AUTO=List.of(8_000_000,6_000_000,4_000_000,2_000_000,1_500_000);
    private static final List<Integer> ECONOMY=List.of(2_000_000,1_500_000,1_000_000,750_000);
    static final DesktopVideoProfile DEFAULT=new DesktopVideoProfile("hd",30,8_000_000,0);
    static final Map<String,Object> LIMITS=Map.ofEntries(
            Map.entry("protocolVersion",2), Map.entry("maxCustomMbps",PREVIEW_MAX_CUSTOM_MBPS),
            Map.entry("productMaxCustomMbps",PRODUCT_MAX_CUSTOM_MBPS), Map.entry("liveAdaptation",true),
            Map.entry("frameRates",List.of(30,60,90,144)), Map.entry("autoBitratesBps",AUTO),
            Map.entry("autoInitialTier",2), Map.entry("economyBitratesBps",ECONOMY),
            Map.entry("economyInitialTier",1), Map.entry("codec","H264"),
            Map.entry("maxH264Level",42), Map.entry("performanceVerified",false));

    DesktopVideoProfile {
        if(quality==null||!FRAME_RATES.contains(fps)||bitrate<500_000||bitrate>PREVIEW_MAX_BITRATE)
            throw invalid();
        if(quality.equals("custom")){
            if(tier!=0||bitrate%1_000_000!=0||bitrate<1_000_000)throw invalid();
        }else if(rateFor(quality,tier)!=bitrate)throw invalid();
    }

    static final class Unsupported extends IllegalArgumentException {
        Unsupported(){super("自定义码率超过当前预览版的30 Mbps上限，500 Mbps是产品请求上限而非本机已验证能力。");}
    }
    boolean adaptive(){return quality.equals("auto")||quality.equals("economy");}
    DesktopVideoProfile withTier(int value){
        if(!adaptive())throw invalid();
        return new DesktopVideoProfile(quality,fps,rateFor(quality,value),value);
    }
    private static int initialTier(String quality){return quality.equals("auto")?2:quality.equals("economy")?1:0;}
    private static int rateFor(String quality,int tier){
        if(quality.equals("auto")||quality.equals("economy")){
            var ladder=quality.equals("auto")?AUTO:ECONOMY;
            if(tier<0||tier>=ladder.size())throw invalid();
            return ladder.get(tier);
        }
        if(tier!=0)throw invalid();
        return switch(quality){case "clear"->2_000_000;case "hd"->8_000_000;case "original"->30_000_000;default->throw invalid();};
    }
    static DesktopVideoProfile parse(Map<String,Object> request){
        if(request.keySet().equals(BASIC))return DEFAULT;
        if(!(request.get("quality") instanceof String quality)||!(request.get("fps") instanceof Long fps)
                ||fps<30||fps>144||!FRAME_RATES.contains(fps.intValue()))throw invalid();
        var fields=new HashSet<>(BASIC);fields.add("quality");fields.add("fps");
        int rate,tier=initialTier(quality);
        if(quality.equals("custom")){
            fields.add("bitrateMbps");
            if(!(request.get("bitrateMbps") instanceof Long value)||value<1||value>PRODUCT_MAX_CUSTOM_MBPS)throw invalid();
            if(value>PREVIEW_MAX_CUSTOM_MBPS)throw new Unsupported();
            rate=value.intValue()*1_000_000;
        }else{
            if(quality.equals("auto")||quality.equals("economy")){
                if(request.containsKey("tier")){
                    fields.add("tier");
                    if(!(request.get("tier") instanceof Long value)||value<0||value>Integer.MAX_VALUE)throw invalid();
                    tier=value.intValue();
                }
            }
            rate=rateFor(quality,tier);
        }
        if(!request.keySet().equals(fields))throw invalid();
        return new DesktopVideoProfile(quality,fps.intValue(),rate,tier);
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("画质、码率或帧率设置无效。");}
}
