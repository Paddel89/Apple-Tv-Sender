import com.android.apksig.ApkSigner;
import java.io.*; import java.security.*; import java.security.cert.X509Certificate; import java.util.*;
public class Sign { public static void main(String[] a) throws Exception {
  KeyStore ks=KeyStore.getInstance("PKCS12"); ks.load(new FileInputStream(a[0]),"android".toCharArray());
  PrivateKey k=(PrivateKey)ks.getKey("key","android".toCharArray());
  X509Certificate c=(X509Certificate)ks.getCertificate("key");
  ApkSigner.SignerConfig sc=new ApkSigner.SignerConfig.Builder("CERT",k,Collections.singletonList(c)).build();
  new ApkSigner.Builder(Collections.singletonList(sc)).setInputApk(new File(a[1])).setOutputApk(new File(a[2]))
   .setV1SigningEnabled(false).setV2SigningEnabled(true).setMinSdkVersion(29).build().sign();
}}
