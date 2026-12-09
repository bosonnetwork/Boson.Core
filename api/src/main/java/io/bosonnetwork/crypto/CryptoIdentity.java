/*
 * Copyright (c) 2023 -      bosonnetwork.io
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package io.bosonnetwork.crypto;

import java.util.Arrays;
import java.util.Objects;
import javax.security.auth.Destroyable;

import org.jspecify.annotations.Nullable;

import io.bosonnetwork.CryptoContext;
import io.bosonnetwork.Id;
import io.bosonnetwork.Identity;

/**
 * Implements the {@link Identity} interface using cryptographic key pairs.
 * Provides functionality for signing, verifying, encrypting, and decrypting data
 * using signature and encryption key pairs.
 */
public class CryptoIdentity implements Identity, Destroyable {
	private final Id id;
	private final Signature.KeyPair keyPair;
	// Lazily initialized on first encryption use; coordinated with destroy() via this monitor.
	private volatile CryptoBox.@Nullable KeyPair encryptionKeyPair;
	private volatile boolean destroyed = false;

	/**
	 * Constructs a new {@code CryptoIdentity} with a randomly generated signature key pair.
	 */
	public CryptoIdentity() {
		this(Signature.KeyPair.random());
	}

	/**
	 * Constructs a new {@code CryptoIdentity} from the given private key bytes.
	 *
	 * @param privateKey the private key bytes used to create the signature key pair
	 */
	public CryptoIdentity(byte[] privateKey) {
		this(Signature.KeyPair.fromPrivateKey(privateKey));
	}

	/**
	 * Constructs a new {@code CryptoIdentity} from the given signature key pair.
	 *
	 * @param keyPair the signature key pair to use for this identity
	 */
	public CryptoIdentity(Signature.KeyPair keyPair) {
		this.keyPair = keyPair;
		this.id = Id.of(keyPair.publicKey().bytes());
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public Id getId() {
		return id;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public byte[] sign(byte[] data) {
		Objects.requireNonNull(data, "data");
		return Signature.sign(data, keyPair.privateKey());
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public boolean verify(byte[] data, byte[] signature) {
		Objects.requireNonNull(data, "data");
		Objects.requireNonNull(signature, "signature");
		return Signature.verify(data, signature, keyPair.publicKey());
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public byte[] encrypt(Id recipient, byte[] data) throws CryptoException {
		Objects.requireNonNull(recipient, "recipient");
		Objects.requireNonNull(data, "data");

		// TODO: how to avoid the memory copy?!
		CryptoBox.Nonce nonce = CryptoBox.Nonce.random();
		CryptoBox.PublicKey pk = recipient.toEncryptionKey();
		CryptoBox.PrivateKey sk = getEncryptionKeyPair().privateKey();
		byte[] cipher = CryptoBox.encrypt(data, pk, sk, nonce);

		byte[] buf = new byte[CryptoBox.Nonce.BYTES + cipher.length];
		System.arraycopy(nonce.bytes(), 0, buf, 0, CryptoBox.Nonce.BYTES);
		System.arraycopy(cipher, 0, buf, CryptoBox.Nonce.BYTES, cipher.length);
		return buf;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public byte[] encrypt(Id recipient, byte[] nonce, byte[] data) throws CryptoException {
		Objects.requireNonNull(recipient, "recipient");
		Objects.requireNonNull(nonce, "nonce");
		Objects.requireNonNull(data, "data");

		CryptoBox.Nonce n = CryptoBox.Nonce.fromBytes(nonce);
		CryptoBox.PublicKey pk = recipient.toEncryptionKey();
		CryptoBox.PrivateKey sk = getEncryptionKeyPair().privateKey();
		return CryptoBox.encrypt(data, pk, sk, n);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public byte[] decrypt(Id sender, byte[] data) throws CryptoException {
		Objects.requireNonNull(sender, "sender");
		Objects.requireNonNull(data, "data");

		if (data.length <= CryptoBox.Nonce.BYTES + CryptoBox.MAC_BYTES)
			throw new CryptoException("Invalid cipher size");

		// TODO: how to avoid the memory copy?!
		byte[] n = Arrays.copyOfRange(data, 0, CryptoBox.Nonce.BYTES);
		CryptoBox.Nonce nonce = CryptoBox.Nonce.fromBytes(n);

		CryptoBox.PublicKey pk = sender.toEncryptionKey();
		CryptoBox.PrivateKey sk = getEncryptionKeyPair().privateKey();
		byte[] cipher = Arrays.copyOfRange(data, CryptoBox.Nonce.BYTES, data.length);
		return CryptoBox.decrypt(cipher, pk, sk, nonce);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public byte[] decrypt(Id sender, byte[] nonce, byte[] data) throws CryptoException {
		Objects.requireNonNull(sender, "sender");
		Objects.requireNonNull(nonce, "nonce");
		Objects.requireNonNull(data, "data");

		if (data.length <= CryptoBox.MAC_BYTES)
			throw new CryptoException("Invalid cipher size");

		CryptoBox.Nonce n = CryptoBox.Nonce.fromBytes(nonce);

		CryptoBox.PublicKey pk = sender.toEncryptionKey();
		CryptoBox.PrivateKey sk = getEncryptionKeyPair().privateKey();
		return CryptoBox.decrypt(data, pk, sk, n);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public CryptoContext createCryptoContext(Id id) throws CryptoException {
		Objects.requireNonNull(id, "id");

		CryptoBox.PublicKey pk = id.toEncryptionKey();
		CryptoBox box = CryptoBox.fromKeys(pk, getEncryptionKeyPair().privateKey());
		return new CryptoContext(id, box);
	}

	/**
	 * Returns the signature key pair used by this identity.
	 *
	 * @return the {@link Signature.KeyPair}
	 */
	public Signature.KeyPair getKeyPair() {
		return keyPair;
	}

	/**
	 * Returns the encryption key pair derived from the signature key pair.
	 *
	 * @return the {@link CryptoBox.KeyPair} used for encryption and decryption
	 * @throws IllegalStateException if this identity has been destroyed
	 */
	public CryptoBox.KeyPair getEncryptionKeyPair() {
		if (destroyed)
			throw new IllegalStateException("Identity has been destroyed");

		CryptoBox.KeyPair k = this.encryptionKeyPair;
		if (k == null) {
			synchronized (this) {
				if (destroyed)
					throw new IllegalStateException("Identity has been destroyed");

				k = this.encryptionKeyPair;
				if (k == null) {
					k = CryptoBox.KeyPair.fromSignatureKeyPair(keyPair);
					this.encryptionKeyPair = k;
				}
			}
		}
		return k;
	}

	@Override
	public int hashCode() {
		return Objects.hash(id);
	}

	@Override
	public boolean equals(Object o) {
		if (this == o)
			return true;

		if (o instanceof CryptoIdentity that)
			return this.id.equals(that.id);

		return false;
	}

	/**
	 * Destroys this identity, wiping the underlying signature and encryption key material.
	 * After this call the identity must not be used for further cryptographic operations.
	 */
	@Override
	public synchronized void destroy() {
		if (!destroyed) {
			destroyed = true;
			keyPair.destroy();
			CryptoBox.KeyPair k = this.encryptionKeyPair;
			if (k != null) {
				k.destroy();
				this.encryptionKeyPair = null;
			}
		}
	}

	/**
	 * Determine if this identity has been destroyed.
	 *
	 * @return true if this identity has been destroyed, false otherwise.
	 */
	@Override
	public boolean isDestroyed() {
		return destroyed;
	}
}