package com.marcelo.huba50;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * Controle da TV pela rede (Android TV Remote v2, o mesmo do app Google Home).
 * Só Java puro, sem nada do Android, para poder ser testado fora do aparelho.
 */
public class TvRede {
    public static final String PARADO = "parado", CONECTANDO = "conectando", CODIGO = "codigo",
            PAREANDO = "pareando", PRONTO = "pronto", PRECISA_PAREAR = "parear", ERRO = "erro";

    private static final int VALOR_RECURSOS = 1 | 2 | 32 | 64 | 512; // ping, teclas, energia, volume, abrir app
    private static final int ESPERA_LIGAR_MS = 4000, ESPERA_LER_MS = 20000, ESPERA_CODIGO_MS = 120000;

    private final File pasta;
    private final int portaControle, portaParear;
    private final ExecutorService fila = Executors.newSingleThreadExecutor();
    private volatile String estado = PARADO, mensagem = "";
    private volatile String host = "";
    private volatile SSLSocket controle, parear;
    private X509Certificate cert;
    private PrivateKey chave;

    public TvRede(File pasta) { this(pasta, 6466, 6467); }

    public TvRede(File pasta, int portaControle, int portaParear) {
        this.pasta = pasta;
        this.portaControle = portaControle;
        this.portaParear = portaParear;
    }

    public String estado() { return estado; }
    public String mensagem() { return mensagem; }

    public void usar(String novoHost) {
        if (novoHost.equals(host)) return;
        host = novoHost;
        fila.execute(() -> { fechar(controle); controle = null; muda(PARADO, ""); });
    }

    public void conectar() { fila.execute(() -> abrirControle()); }

    /** Pede para a TV mostrar o código. */
    public void iniciarPareamento() { fila.execute(this::pedirCodigo); }

    public void enviarCodigo(String codigo) { fila.execute(() -> mandarCodigo(codigo)); }

    public void tecla(int codigo) {
        fila.execute(() -> {
            // Uma nova tentativa, caso a conexão antiga tenha caído sem avisar
            for (int i = 0; i < 2; i++) {
                if (!abrirControle()) return;
                SSLSocket s = controle;
                try {
                    enviar(s, msg(10, junta(num(1, codigo), num(2, 3))));
                    return;
                } catch (Exception e) {
                    fechar(s);
                    if (controle == s) controle = null;
                }
            }
            muda(ERRO, "A TV não respondeu");
        });
    }

    // ---------- controle (porta 6466) ----------

    private boolean abrirControle() {
        SSLSocket atual = controle;
        if (atual != null && !atual.isClosed() && PRONTO.equals(estado)) return true;
        if (host.isEmpty()) { muda(PARADO, ""); return false; }
        muda(CONECTANDO, "");
        SSLSocket s = null;
        boolean ligou = false;
        try {
            Socket cru = new Socket();
            cru.connect(new InetSocketAddress(host, portaControle), ESPERA_LIGAR_MS);
            ligou = true;
            s = tls(cru, portaControle);
            s.setSoTimeout(ESPERA_LER_MS);
            s.startHandshake();
            InputStream in = s.getInputStream();
            // Conversa inicial até a TV dizer que está pronta
            while (true) {
                byte[] m = receber(in);
                responder(s, m);
                if (campo(m, 40) != null) break;
            }
            controle = s;
            muda(PRONTO, "");
            final SSLSocket meu = s;
            Thread t = new Thread(() -> ouvir(meu), "tv-rede");
            t.setDaemon(true);
            t.start();
            return true;
        } catch (SSLException e) {
            fechar(s);
            muda(PRECISA_PAREAR, "");
        } catch (Exception e) {
            fechar(s);
            // Algumas TVs só derrubam a conexão quando o aparelho não está pareado
            if (ligou && !(e instanceof java.net.SocketTimeoutException) && e instanceof IOException) muda(PRECISA_PAREAR, "");
            else muda(ERRO, "Não achei a TV na rede");
        }
        return false;
    }

    private void ouvir(SSLSocket s) {
        try {
            InputStream in = s.getInputStream();
            while (true) responder(s, receber(in));
        } catch (Exception e) {
            fechar(s);
            if (controle == s) { controle = null; muda(PARADO, ""); }
        }
    }

    private void responder(SSLSocket s, byte[] m) throws IOException {
        byte[] c;
        if ((c = campo(m, 1)) != null) {
            int recursos = VALOR_RECURSOS & (int) numero(c, 1);
            byte[] info = junta(num(3, 1), txt(4, "1"), txt(5, "atvremote"), txt(6, "1.0.0"));
            enviar(s, msg(1, junta(num(1, recursos), msg(2, info))));
        } else if (campo(m, 2) != null) {
            enviar(s, msg(2, num(1, VALOR_RECURSOS)));
        } else if ((c = campo(m, 8)) != null) {
            enviar(s, msg(9, num(1, numero(c, 1))));
        }
    }

    // ---------- pareamento (porta 6467) ----------

    private void pedirCodigo() {
        fechar(parear);
        parear = null;
        if (host.isEmpty()) { muda(PARADO, ""); return; }
        muda(PAREANDO, "");
        SSLSocket s = null;
        try {
            Socket cru = new Socket();
            cru.connect(new InetSocketAddress(host, portaParear), ESPERA_LIGAR_MS);
            s = tls(cru, portaParear);
            s.setSoTimeout(10000);
            s.startHandshake();
            InputStream in = s.getInputStream();
            byte[] hexa = junta(num(1, 3), num(2, 6));
            enviar(s, polo(10, junta(txt(1, "atvremote"), txt(2, "Porta-retrato"))));
            exige(in, 11);
            enviar(s, polo(20, junta(msg(1, hexa), num(3, 1))));
            exige(in, 20);
            enviar(s, polo(30, junta(msg(1, hexa), num(2, 1))));
            exige(in, 31);
            s.setSoTimeout(ESPERA_CODIGO_MS);
            parear = s;
            muda(CODIGO, "");
        } catch (Exception e) {
            fechar(s);
            muda(ERRO, "A TV não aceitou parear");
        }
    }

    private void mandarCodigo(String texto) {
        SSLSocket s = parear;
        String codigo = texto == null ? "" : texto.trim().toUpperCase(java.util.Locale.ROOT);
        if (s == null || s.isClosed()) { muda(PRECISA_PAREAR, "O código venceu, peça outro"); return; }
        if (!codigo.matches("[0-9A-F]{6}")) { muda(CODIGO, "O código tem 6 letras ou números"); return; }
        try {
            RSAPublicKey minha = (RSAPublicKey) cert.getPublicKey();
            RSAPublicKey dela = (RSAPublicKey) s.getSession().getPeerCertificates()[0].getPublicKey();
            byte[] b = new BigInteger("1" + codigo, 16).toByteArray(); // 01 + 3 bytes do código
            MessageDigest h = MessageDigest.getInstance("SHA-256");
            h.update(semSinal(minha.getModulus()));
            h.update(semSinal(minha.getPublicExponent()));
            h.update(semSinal(dela.getModulus()));
            h.update(semSinal(dela.getPublicExponent()));
            h.update(b, 2, 2);
            byte[] segredo = h.digest();
            if (segredo[0] != b[1]) { muda(CODIGO, "Código errado, confira na TV"); return; }
            muda(PAREANDO, "");
            s.setSoTimeout(10000);
            enviar(s, polo(40, bytes(1, segredo)));
            exige(s.getInputStream(), 41);
            fechar(s);
            parear = null;
            abrirControle();
        } catch (Exception e) {
            fechar(s);
            parear = null;
            muda(PRECISA_PAREAR, "Não deu certo, peça outro código");
        }
    }

    private static void exige(InputStream in, int campo) throws IOException {
        byte[] m = receber(in);
        if (numero(m, 2) != 200 || campo(m, campo) == null) throw new IOException("resposta inesperada");
    }

    // ---------- TLS e certificado deste aparelho ----------

    private SSLSocket tls(Socket cru, int porta) throws Exception {
        carregarCertificado();
        SSLContext ctx = SSLContext.getInstance("TLS");
        // O certificado da TV é feito por ela mesma; quem garante que é ela é o código do pareamento
        ctx.init(new KeyManager[]{new MinhaChave()}, new TrustManager[]{new AceitaTv()}, new SecureRandom());
        return (SSLSocket) ctx.getSocketFactory().createSocket(cru, host, porta, true);
    }

    private synchronized void carregarCertificado() throws Exception {
        if (cert != null) return;
        File f = new File(pasta, "tv_rede.bin");
        if (f.exists()) {
            try (DataInputStream d = new DataInputStream(new FileInputStream(f))) {
                byte[] k = new byte[d.readInt()]; d.readFully(k);
                byte[] c = new byte[d.readInt()]; d.readFully(c);
                chave = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(k));
                cert = lerCert(c);
                return;
            } catch (Exception e) { cert = null; }
        }
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair par = g.generateKeyPair();
        byte[] c = criarCert(par);
        File tmp = new File(pasta, "tv_rede.tmp");
        try (DataOutputStream d = new DataOutputStream(new FileOutputStream(tmp))) {
            byte[] k = par.getPrivate().getEncoded();
            d.writeInt(k.length); d.write(k);
            d.writeInt(c.length); d.write(c);
        }
        if (!tmp.renameTo(f)) throw new IOException("não salvou a chave");
        chave = par.getPrivate();
        cert = lerCert(c);
    }

    private static X509Certificate lerCert(byte[] der) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new java.io.ByteArrayInputStream(der));
    }

    /** Certificado X.509 v3 assinado por ele mesmo, montado à mão (o Android não tem uma função pronta). */
    private static byte[] criarCert(KeyPair par) throws Exception {
        byte[] sha256Rsa = der(0x30, new byte[]{0x06, 0x09, 0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x01, 0x0B, 0x05, 0x00});
        byte[] nome = der(0x30, der(0x31, der(0x30, new byte[]{0x06, 0x03, 0x55, 0x04, 0x03},
                der(0x0C, "Hub A50".getBytes(StandardCharsets.UTF_8)))));
        byte[] validade = der(0x30, der(0x17, "200101000000Z".getBytes(StandardCharsets.US_ASCII)),
                der(0x17, "491231235959Z".getBytes(StandardCharsets.US_ASCII)));
        byte[] ca = der(0x30, new byte[]{0x06, 0x03, 0x55, 0x1D, 0x13}, der(0x04, der(0x30, new byte[]{0x01, 0x01, (byte) 0xFF})));
        byte[] tbs = der(0x30,
                der(0xA0, new byte[]{0x02, 0x01, 0x02}),
                der(0x02, new BigInteger(63, new SecureRandom()).add(BigInteger.ONE).toByteArray()),
                sha256Rsa, nome, validade, nome,
                par.getPublic().getEncoded(),
                der(0xA3, der(0x30, ca)));
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(par.getPrivate());
        s.update(tbs);
        return der(0x30, tbs, sha256Rsa, der(0x03, new byte[]{0}, s.sign()));
    }

    private static byte[] der(int tipo, byte[]... partes) {
        byte[] c = junta(partes);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tipo);
        if (c.length < 128) o.write(c.length);
        else if (c.length < 256) { o.write(0x81); o.write(c.length); }
        else { o.write(0x82); o.write(c.length >> 8); o.write(c.length); }
        o.write(c, 0, c.length);
        return o.toByteArray();
    }

    private class MinhaChave extends X509ExtendedKeyManager {
        public String[] getClientAliases(String t, Principal[] i) { return new String[]{"hub"}; }
        public String chooseClientAlias(String[] t, Principal[] i, Socket s) { return "hub"; }
        @Override public String chooseEngineClientAlias(String[] t, Principal[] i, SSLEngine e) { return "hub"; }
        public String[] getServerAliases(String t, Principal[] i) { return null; }
        public String chooseServerAlias(String t, Principal[] i, Socket s) { return null; }
        public X509Certificate[] getCertificateChain(String a) { return new X509Certificate[]{cert}; }
        public PrivateKey getPrivateKey(String a) { return chave; }
    }

    private static class AceitaTv implements X509TrustManager {
        public void checkClientTrusted(X509Certificate[] c, String t) { }
        public void checkServerTrusted(X509Certificate[] c, String t) { }
        public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }

    // ---------- mensagens (protobuf simples) ----------

    private static byte[] polo(int campo, byte[] conteudo) { return junta(num(1, 2), num(2, 200), msg(campo, conteudo)); }

    private static void enviar(SSLSocket s, byte[] m) throws IOException {
        OutputStream o = s.getOutputStream();
        synchronized (s) { o.write(junta(varint(m.length), m)); o.flush(); }
    }

    private static byte[] receber(InputStream in) throws IOException {
        int tam = 0;
        for (int d = 0; ; d += 7) {
            int b = in.read();
            if (b < 0 || d > 28) throw new IOException("conexão encerrada");
            tam |= (b & 0x7F) << d;
            if (b < 128) break;
        }
        if (tam < 0 || tam > 1 << 20) throw new IOException("mensagem grande demais");
        byte[] m = new byte[tam];
        for (int n = 0; n < tam; ) {
            int r = in.read(m, n, tam - n);
            if (r < 0) throw new IOException("conexão encerrada");
            n += r;
        }
        return m;
    }

    private static byte[] varint(long v) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        while ((v & ~0x7FL) != 0) { o.write((int) (v & 0x7F) | 0x80); v >>>= 7; }
        o.write((int) v);
        return o.toByteArray();
    }

    private static byte[] num(int campo, long v) { return junta(varint(campo << 3), varint(v)); }
    private static byte[] bytes(int campo, byte[] v) { return junta(varint(campo << 3 | 2), varint(v.length), v); }
    private static byte[] msg(int campo, byte[] v) { return bytes(campo, v); }
    private static byte[] txt(int campo, String v) { return bytes(campo, v.getBytes(StandardCharsets.UTF_8)); }

    private static byte[] junta(byte[]... partes) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : partes) o.write(p, 0, p.length);
        return o.toByteArray();
    }

    /** Conteúdo de um campo do tipo mensagem, ou null se ele não veio. */
    private static byte[] campo(byte[] m, int qual) { return (byte[]) procura(m, qual, true); }
    private static long numero(byte[] m, int qual) { Object o = procura(m, qual, false); return o == null ? 0 : (Long) o; }

    private static Object procura(byte[] m, int qual, boolean querBytes) {
        int[] p = {0};
        while (p[0] < m.length) {
            long tag = leVarint(m, p);
            int campo = (int) (tag >>> 3), tipo = (int) (tag & 7);
            if (tipo == 0) {
                long v = leVarint(m, p);
                if (campo == qual && !querBytes) return v;
            } else if (tipo == 2) {
                int n = (int) leVarint(m, p);
                if (n < 0 || n > m.length - p[0]) return null;
                if (campo == qual && querBytes) return java.util.Arrays.copyOfRange(m, p[0], p[0] + n);
                p[0] += n;
            } else if (tipo == 5) p[0] += 4;
            else if (tipo == 1) p[0] += 8;
            else return null;
        }
        return null;
    }

    private static long leVarint(byte[] m, int[] p) {
        long v = 0;
        for (int d = 0; p[0] < m.length && d < 64; d += 7) {
            byte b = m[p[0]++];
            v |= (long) (b & 0x7F) << d;
            if (b >= 0) break;
        }
        return v;
    }

    private static byte[] semSinal(BigInteger n) {
        byte[] b = n.toByteArray();
        return b[0] == 0 ? java.util.Arrays.copyOfRange(b, 1, b.length) : b;
    }

    private void muda(String e, String m) { mensagem = m; estado = e; }
    private static void fechar(Socket s) { if (s != null) try { s.close(); } catch (IOException e) { } }
}
