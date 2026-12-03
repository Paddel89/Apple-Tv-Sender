import de.atvsender.*;
public class ClientTest { public static void main(String[] a) throws Exception {
  AirPlayClient.Log log = s -> System.out.println("  [client] "+s);
  AirPlayClient c=new AirPlayClient("127.0.0.1",Integer.parseInt(a[0]),log); c.connect();
  c.pairStart(); AirPlayClient.Credentials cr=c.pairFinish("1234"); c.close();
  AirPlayClient c2=new AirPlayClient("127.0.0.1",Integer.parseInt(a[0]),log); c2.connect();
  c2.verify(AirPlayClient.Credentials.parse(cr.serialize()));
  c2.playUrl("http://192.168.8.50:7100/media.mp4", 30);
  Thread.sleep(800); System.out.println("  state="+c2.playbackState());
  System.out.println("  info: "+c2.playbackInfo());
  c2.setRate(0); Thread.sleep(600); System.out.println("  state="+c2.playbackState());
  System.out.println("  vol code="+c2.setVolume(50)); c2.seek(60); Thread.sleep(300); System.out.println("  pos="+c2.position()+" dur="+c2.duration());
  Thread.sleep(2200); c2.stop(); System.out.println("CLIENT OK");
}}
