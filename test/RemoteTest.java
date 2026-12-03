import de.atvsender.*;
public class RemoteTest { public static void main(String[] a) throws Exception {
  AirPlayClient.Log log = s -> System.out.println("  [remote] "+s);
  int port = Integer.parseInt(a[0]);
  RemoteClient r = new RemoteClient("127.0.0.1", port, log); r.connect(); r.pairStart();
  AirPlayClient.Credentials c = r.pairFinish("1111"); r.close();
  RemoteClient r2 = new RemoteClient("127.0.0.1", port, log); r2.connect();
  AirPlayClient.Credentials c2=AirPlayClient.Credentials.parse(c.serialize()); r2.verify(c2);
  r2.start("aabbccddeeff", c2);
  r2.press(RemoteClient.SELECT); r2.press(RemoteClient.VOL_UP);
  System.out.println("  apps=" + r2.apps());
  r2.launchApp("com.google.ios.youtube");
  r2.close(); System.out.println("REMOTE OK");
}}
