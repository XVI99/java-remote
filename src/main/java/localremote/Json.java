package localremote;

import java.util.*;

/** Small strict JSON codec for bounded HTTP messages, not Java object deserialization. */
final class Json {
    static Object parse(String text) {
        Parser p = new Parser(text); Object value=p.value(0); p.ws();
        if (p.i!=text.length()) throw new IllegalArgumentException("JSON尾部无效");
        return value;
    }
    @SuppressWarnings("unchecked") static Map<String,Object> object(String text) {
        Object o=parse(text); if (!(o instanceof Map)) throw new IllegalArgumentException("需要JSON对象");
        return (Map<String,Object>)o;
    }
    static String stringify(Object value) {
        StringBuilder b=new StringBuilder(); append(b,value); return b.toString();
    }
    private static void append(StringBuilder b,Object v) {
        if(v==null){b.append("null");return;}
        if(v instanceof String s){quote(b,s);return;}
        if(v instanceof Number || v instanceof Boolean){b.append(v);return;}
        if(v instanceof Map<?,?> m){b.append('{');boolean first=true;for(var e:m.entrySet()){if(!first)b.append(',');first=false;quote(b,e.getKey().toString());b.append(':');append(b,e.getValue());}b.append('}');return;}
        if(v instanceof Iterable<?> a){b.append('[');boolean first=true;for(Object x:a){if(!first)b.append(',');first=false;append(b,x);}b.append(']');return;}
        throw new IllegalArgumentException("unsupported JSON value");
    }
    private static void quote(StringBuilder b,String s){
        b.append('"');for(int i=0;i<s.length();i++){char c=s.charAt(i);switch(c){case '"'->b.append("\\\"");case '\\'->b.append("\\\\");case '\n'->b.append("\\n");case '\r'->b.append("\\r");case '\t'->b.append("\\t");default->{if(c<32)b.append(String.format("\\u%04x",(int)c));else b.append(c);}}}b.append('"');
    }
    private static final class Parser {
        final String s;int i;Parser(String s){this.s=s;}
        void ws(){while(i<s.length() && " \r\n\t".indexOf(s.charAt(i))>=0)i++;}
        Object value(int depth){
            if(depth>12)throw new IllegalArgumentException("JSON嵌套过深");ws();if(i>=s.length())throw bad();char c=s.charAt(i);
            if(c=='"')return string();
            if(c=='{'){i++;Map<String,Object> m=new LinkedHashMap<>();ws();if(take('}'))return m;do{ws();String k=string();ws();need(':');Object v=value(depth+1);if(m.containsKey(k))throw bad();m.put(k,v);ws();if(take('}'))return m;need(',');}while(true);}
            if(c=='['){i++;List<Object>a=new ArrayList<>();ws();if(take(']'))return a;do{a.add(value(depth+1));ws();if(take(']'))return a;need(',');}while(true);}
            if(s.startsWith("true",i)){i+=4;return true;}if(s.startsWith("false",i)){i+=5;return false;}if(s.startsWith("null",i)){i+=4;return null;}
            int start=i;if(take('-')&&i>=s.length())throw bad();if(take('0')){if(i<s.length()&&Character.isDigit(s.charAt(i)))throw bad();}else{if(i>=s.length()||s.charAt(i)<'1'||s.charAt(i)>'9')throw bad();while(i<s.length()&&s.charAt(i)>='0'&&s.charAt(i)<='9')i++;}
            // Control API deliberately accepts only integral JSON numbers.
            try{return Long.parseLong(s.substring(start,i));}catch(NumberFormatException ex){throw bad();}
        }
        String string(){need('"');StringBuilder b=new StringBuilder();while(i<s.length()){char c=s.charAt(i++);if(c=='"')return b.toString();if(c<32)throw bad();if(c=='\\'){if(i>=s.length())throw bad();char e=s.charAt(i++);switch(e){case '"','\\','/'->b.append(e);case 'b'->b.append('\b');case 'f'->b.append('\f');case 'n'->b.append('\n');case 'r'->b.append('\r');case 't'->b.append('\t');case 'u'->{if(i+4>s.length())throw bad();try{b.append((char)Integer.parseInt(s.substring(i,i+4),16));}catch(NumberFormatException ex){throw bad();}i+=4;}default->throw bad();}}else b.append(c);}throw bad();}
        boolean take(char c){if(i<s.length()&&s.charAt(i)==c){i++;return true;}return false;}
        void need(char c){if(!take(c))throw bad();}
        IllegalArgumentException bad(){return new IllegalArgumentException("JSON格式无效");}
    }
}
