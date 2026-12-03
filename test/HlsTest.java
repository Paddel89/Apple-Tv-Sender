import de.atvsender.HlsStream;
import java.nio.file.*; import java.util.*;
public class HlsTest { public static void main(String[] a) throws Exception {
  byte[] h=Files.readAllBytes(Paths.get("build/t.h264")), aac=Files.readAllBytes(Paths.get("build/t.aac"));
  // split NALs
  List<int[]> nals=new ArrayList<>();
  for(int i=0;i+3<h.length;i++){ if(h[i]==0&&h[i+1]==0&&h[i+2]==1){ int s=i+3; nals.add(new int[]{ (i>0&&h[i-1]==0)?i-1:i, s}); i+=2; } }
  List<byte[]> frames=new ArrayList<>(); List<Boolean> keys=new ArrayList<>();
  int auStart=-1; boolean key=false;
  for(int k=0;k<nals.size();k++){ int st=nals.get(k)[0], t=h[nals.get(k)[1]]&0x1f; int end=k+1<nals.size()?nals.get(k+1)[0]:h.length;
    if(auStart<0) auStart=st;
    if(t==1||t==5){ if(t==5) key=true; frames.add(Arrays.copyOfRange(h,auStart,end)); keys.add(key); auStart=-1; key=false; } }
  List<byte[]> af=new ArrayList<>(); for(int p=0;p+7<aac.length;){ int len=((aac[p+3]&3)<<11)|((aac[p+4]&0xff)<<3)|((aac[p+5]&0xff)>>5); af.add(Arrays.copyOfRange(aac,p,p+len)); p+=len; }
  HlsStream hs=new HlsStream(true, s->System.out.println("  [hls] "+s));
  int port=hs.start(0);
  int vi=0, ai=0;
  while(vi<frames.size()||ai<af.size()){
    long vp=90000+vi*3000L, ap=90000+ai*1024L*90000/44100;
    if(vi<frames.size()&&(ai>=af.size()||vp<=ap)){ hs.writeVideo(frames.get(vi),vp,keys.get(vi)); vi++; }
    else { byte[] f=af.get(ai); byte[] raw=Arrays.copyOfRange(f,7,f.length); hs.writeAudio(Crypto2.cat(HlsStream.adts(raw.length,4,2),raw),ap); ai++; }
  }
  hs.writeVideo(frames.get(0), 90000+frames.size()*3000L, true); // close last segment
  System.out.println("frames="+frames.size()+" audio="+af.size()+" port="+port);
  System.out.println(hs.playlist());
  // fetch over HTTP
  java.net.URL u=new java.net.URL("http://127.0.0.1:"+port+"/live.m3u8"); String pl=new String(u.openStream().readAllBytes());
  StringBuilder vod=new StringBuilder();
  for(String l:pl.split("\n")){ if(l.endsWith(".ts")){ byte[] d=new java.net.URL("http://127.0.0.1:"+port+"/"+l).openStream().readAllBytes(); Files.write(Paths.get("build/"+l),d);} vod.append(l).append("\n"); }
  vod.append("#EXT-X-ENDLIST\n"); Files.write(Paths.get("build/vod.m3u8"),vod.toString().getBytes());
  hs.stop();
}
static class Crypto2{ static byte[] cat(byte[] a,byte[] b){ byte[] o=Arrays.copyOf(a,a.length+b.length); System.arraycopy(b,0,o,a.length,b.length); return o; } }
}
