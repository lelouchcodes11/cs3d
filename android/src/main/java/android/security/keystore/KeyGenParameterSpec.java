package android.security.keystore;

import java.math.BigInteger;
import java.security.spec.AlgorithmParameterSpec;
import java.util.Date;
import javax.security.auth.x500.X500Principal;

public final class KeyGenParameterSpec implements AlgorithmParameterSpec {
    private static final X500Principal DEFAULT_CERT_SUBJECT = new X500Principal("CN=fake");
    private static final BigInteger DEFAULT_CERT_SERIAL_NUMBER = BigInteger.ONE;
    private static final Date DEFAULT_CERT_NOT_BEFORE = new Date(0L);
    private static final Date DEFAULT_CERT_NOT_AFTER = new Date(2461449600000L);

    private final String mKeystoreAlias;
    private final int mPurposes;
    private final String[] mBlockModes;
    private final String[] mEncryptionPaddings;
    private final String[] mSignaturePaddings;
    private final String[] mDigests;
    private final int mKeySize;
    private final boolean mUserAuthenticationRequired;
    private final boolean mRandomizedEncryptionRequired;
    private final boolean mInvalidatedByBiometricEnrollment;
    private final boolean mUnlockedDeviceRequired;
    private final boolean mIsStrongBoxBacked;
    private final AlgorithmParameterSpec mSpec;
    private final byte[] mAttestationChallenge;
    private final int mUserAuthenticationValidityDurationSeconds;
    private final Date mKeyValidityStart;
    private final Date mKeyValidityEnd;
    private final X500Principal mCertificateSubject;
    private final BigInteger mCertificateSerialNumber;
    private final Date mCertificateNotBefore;
    private final Date mCertificateNotAfter;

    private KeyGenParameterSpec(Builder b) {
        mKeystoreAlias = b.mKeystoreAlias;
        mPurposes = b.mPurposes;
        mBlockModes = cloneStrings(b.mBlockModes);
        mEncryptionPaddings = cloneStrings(b.mEncryptionPaddings);
        mSignaturePaddings = cloneStrings(b.mSignaturePaddings);
        mDigests = b.mDigests == null ? null : b.mDigests.clone();
        mKeySize = b.mKeySize;
        mUserAuthenticationRequired = b.mUserAuthenticationRequired;
        mRandomizedEncryptionRequired = b.mRandomizedEncryptionRequired;
        mInvalidatedByBiometricEnrollment = b.mInvalidatedByBiometricEnrollment;
        mUnlockedDeviceRequired = b.mUnlockedDeviceRequired;
        mIsStrongBoxBacked = b.mIsStrongBoxBacked;
        mSpec = b.mSpec;
        mAttestationChallenge = b.mAttestationChallenge == null ? null : b.mAttestationChallenge.clone();
        mUserAuthenticationValidityDurationSeconds = b.mUserAuthenticationValidityDurationSeconds;
        mKeyValidityStart = cloneDate(b.mKeyValidityStart);
        mKeyValidityEnd = cloneDate(b.mKeyValidityEnd);
        mCertificateSubject = b.mCertificateSubject != null ? b.mCertificateSubject : DEFAULT_CERT_SUBJECT;
        mCertificateSerialNumber = b.mCertificateSerialNumber != null ? b.mCertificateSerialNumber : DEFAULT_CERT_SERIAL_NUMBER;
        mCertificateNotBefore = b.mCertificateNotBefore != null ? cloneDate(b.mCertificateNotBefore) : cloneDate(DEFAULT_CERT_NOT_BEFORE);
        mCertificateNotAfter = b.mCertificateNotAfter != null ? cloneDate(b.mCertificateNotAfter) : cloneDate(DEFAULT_CERT_NOT_AFTER);
    }

    private static String[] cloneStrings(String[] src) {
        return src == null ? new String[0] : src.clone();
    }

    private static Date cloneDate(Date d) {
        return d == null ? null : new Date(d.getTime());
    }

    public String getKeystoreAlias() { return mKeystoreAlias; }
    public int getPurposes() { return mPurposes; }
    public String[] getBlockModes() { return cloneStrings(mBlockModes); }
    public String[] getEncryptionPaddings() { return cloneStrings(mEncryptionPaddings); }
    public String[] getSignaturePaddings() { return cloneStrings(mSignaturePaddings); }
    public boolean isDigestsSpecified() { return mDigests != null; }
    public String[] getDigests() {
        if (mDigests == null) throw new IllegalStateException("Digests not specified");
        return mDigests.clone();
    }
    public int getKeySize() { return mKeySize; }
    public boolean isUserAuthenticationRequired() { return mUserAuthenticationRequired; }
    public boolean isRandomizedEncryptionRequired() { return mRandomizedEncryptionRequired; }
    public boolean isInvalidatedByBiometricEnrollment() { return mInvalidatedByBiometricEnrollment; }
    public boolean isUnlockedDeviceRequired() { return mUnlockedDeviceRequired; }
    public boolean isStrongBoxBacked() { return mIsStrongBoxBacked; }
    public AlgorithmParameterSpec getAlgorithmParameterSpec() { return mSpec; }
    public byte[] getAttestationChallenge() { return mAttestationChallenge == null ? null : mAttestationChallenge.clone(); }
    public int getUserAuthenticationValidityDurationSeconds() { return mUserAuthenticationValidityDurationSeconds; }
    public Date getKeyValidityStart() { return cloneDate(mKeyValidityStart); }
    public Date getKeyValidityEnd() { return cloneDate(mKeyValidityEnd); }
    public X500Principal getCertificateSubject() { return mCertificateSubject; }
    public BigInteger getCertificateSerialNumber() { return mCertificateSerialNumber; }
    public Date getCertificateNotBefore() { return cloneDate(mCertificateNotBefore); }
    public Date getCertificateNotAfter() { return cloneDate(mCertificateNotAfter); }

    public static final class Builder {
        private final String mKeystoreAlias;
        private final int mPurposes;
        private String[] mBlockModes = new String[0];
        private String[] mEncryptionPaddings = new String[0];
        private String[] mSignaturePaddings = new String[0];
        private String[] mDigests = null;
        private int mKeySize = -1;
        private boolean mUserAuthenticationRequired = false;
        private boolean mRandomizedEncryptionRequired = true;
        private boolean mInvalidatedByBiometricEnrollment = true;
        private boolean mUnlockedDeviceRequired = false;
        private boolean mIsStrongBoxBacked = false;
        private AlgorithmParameterSpec mSpec = null;
        private byte[] mAttestationChallenge = null;
        private int mUserAuthenticationValidityDurationSeconds = -1;
        private Date mKeyValidityStart = null;
        private Date mKeyValidityEnd = null;
        private X500Principal mCertificateSubject = null;
        private BigInteger mCertificateSerialNumber = null;
        private Date mCertificateNotBefore = null;
        private Date mCertificateNotAfter = null;

        public Builder(String keystoreAlias, int purposes) {
            if (keystoreAlias == null || keystoreAlias.isEmpty()) {
                throw new IllegalArgumentException("keystoreAlias must not be empty");
            }
            mKeystoreAlias = keystoreAlias;
            mPurposes = purposes;
        }

        public Builder setBlockModes(String... blockModes) { mBlockModes = cloneStrings(blockModes); return this; }
        public Builder setEncryptionPaddings(String... paddings) { mEncryptionPaddings = cloneStrings(paddings); return this; }
        public Builder setSignaturePaddings(String... paddings) { mSignaturePaddings = cloneStrings(paddings); return this; }
        public Builder setDigests(String... digests) { mDigests = digests == null ? null : digests.clone(); return this; }
        public Builder setKeySize(int keySize) { mKeySize = keySize; return this; }
        public Builder setUserAuthenticationRequired(boolean required) { mUserAuthenticationRequired = required; return this; }
        public Builder setRandomizedEncryptionRequired(boolean required) { mRandomizedEncryptionRequired = required; return this; }
        public Builder setInvalidatedByBiometricEnrollment(boolean invalidateKey) { mInvalidatedByBiometricEnrollment = invalidateKey; return this; }
        public Builder setUnlockedDeviceRequired(boolean unlockedDeviceRequired) { mUnlockedDeviceRequired = unlockedDeviceRequired; return this; }
        public Builder setIsStrongBoxBacked(boolean isStrongBoxBacked) { mIsStrongBoxBacked = isStrongBoxBacked; return this; }
        public Builder setAlgorithmParameterSpec(AlgorithmParameterSpec spec) { mSpec = spec; return this; }
        public Builder setAttestationChallenge(byte[] attestationChallenge) {
            mAttestationChallenge = attestationChallenge == null ? null : attestationChallenge.clone();
            return this;
        }
        public Builder setUserAuthenticationValidityDurationSeconds(int seconds) { mUserAuthenticationValidityDurationSeconds = seconds; return this; }
        public Builder setKeyValidityStart(Date startDate) { mKeyValidityStart = cloneDate(startDate); return this; }
        public Builder setKeyValidityEnd(Date endDate) { mKeyValidityEnd = cloneDate(endDate); return this; }
        public Builder setCertificateSubject(X500Principal subject) { mCertificateSubject = subject; return this; }
        public Builder setCertificateSerialNumber(BigInteger serialNumber) { mCertificateSerialNumber = serialNumber; return this; }
        public Builder setCertificateNotBefore(Date notBefore) { mCertificateNotBefore = cloneDate(notBefore); return this; }
        public Builder setCertificateNotAfter(Date notAfter) { mCertificateNotAfter = cloneDate(notAfter); return this; }

        public KeyGenParameterSpec build() {
            return new KeyGenParameterSpec(this);
        }
    }
}
