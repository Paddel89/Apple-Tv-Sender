import de.atvsender.Crypto;
import java.security.*; import java.security.spec.*; import java.util.*; import javax.crypto.*; import javax.crypto.spec.*;
public class CryptoTest {
  static void check(boolean b,String m){ if(!b){System.out.println("FAIL "+m); System.exit(1);} }
  public static void main(String[] a) throws Exception {
    Random r=new Random(1);
    for(int t=0;t<20;t++){
      // Ed25519 vs JDK
      byte[] seed=new byte[32]; r.nextBytes(seed); byte[] msg=new byte[r.nextInt(200)]; r.nextBytes(msg);
      byte[] pk=Crypto.ed25519PublicKey(seed); byte[] sig=Crypto.ed25519Sign(seed,msg);
      // JDK private key from seed
      KeyFactory kf=KeyFactory.getInstance("Ed25519");
      PrivateKey sk=kf.generatePrivate(new EdECPrivateKeySpec(NamedParameterSpec.ED25519,seed));
      Signature s=Signature.getInstance("Ed25519"); s.initSign(sk); s.update(msg); byte[] js=s.sign();
      check(Arrays.equals(js,sig),"ed sign "+t);
      check(Crypto.ed25519Verify(pk,msg,sig),"ed verify");
      byte[] bad=sig.clone(); bad[5]^=1; check(!Crypto.ed25519Verify(pk,msg,bad),"ed verify bad");
      // X25519 vs JDK
      byte[] k1=new byte[32],k2=new byte[32]; r.nextBytes(k1); r.nextBytes(k2);
      byte[] p1=Crypto.x25519Base(k1), p2=Crypto.x25519Base(k2);
      check(Arrays.equals(Crypto.x25519(k1,p2),Crypto.x25519(k2,p1)),"x dh");
      KeyFactory xf=KeyFactory.getInstance("XDH");
      PrivateKey xs=xf.generatePrivate(new XECPrivateKeySpec(NamedParameterSpec.X25519,k1));
      byte[] rev=new byte[32]; for(int i=0;i<32;i++) rev[i]=p2[31-i];
      PublicKey xp=xf.generatePublic(new XECPublicKeySpec(NamedParameterSpec.X25519,new java.math.BigInteger(1,rev)));
      KeyAgreement ka=KeyAgreement.getInstance("XDH"); ka.init(xs); ka.doPhase(xp,true);
      check(Arrays.equals(ka.generateSecret(),Crypto.x25519(k1,p2)),"x jdk");
      // ChaCha vs JDK
      byte[] key=new byte[32],nonce=new byte[12],aad=new byte[r.nextInt(20)],pt=new byte[r.nextInt(3000)];
      r.nextBytes(key);r.nextBytes(nonce);r.nextBytes(aad);r.nextBytes(pt);
      Cipher c=Cipher.getInstance("ChaCha20-Poly1305"); c.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key,"ChaCha20"),new IvParameterSpec(nonce)); c.updateAAD(aad);
      byte[] jc=c.doFinal(pt); byte[] mc=Crypto.aeadEncrypt(key,nonce,aad,pt);
      check(Arrays.equals(jc,mc),"chacha");
      check(Arrays.equals(Crypto.aeadDecrypt(key,nonce,aad,mc),pt),"chacha dec");
      mc[0]^=1; check(Crypto.aeadDecrypt(key,nonce,aad,mc)==null,"chacha bad");
    }
    System.out.println("crypto OK");
  }
}
