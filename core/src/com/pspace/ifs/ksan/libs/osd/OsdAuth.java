/*
* Copyright (c) 2021 PSPACE, inc. KSAN Development Team ksan@pspace.co.kr
* KSAN is a suite of free software: you can redistribute it and/or modify it under the terms of
* the GNU General Public License as published by the Free Software Foundation, either version 
* 3 of the License.  See LICENSE for details
*
* 본 프로그램 및 관련 소스코드, 문서 등 모든 자료는 있는 그대로 제공이 됩니다.
* KSAN 프로젝트의 개발자 및 개발사는 이 프로그램을 사용한 결과에 따른 어떠한 책임도 지지 않습니다.
* KSAN 개발팀은 사전 공지, 허락, 동의 없이 KSAN 개발에 관련된 모든 결과물에 대한 LICENSE 방식을 변경 할 권리가 있습니다.
*/
package com.pspace.ifs.ksan.libs.osd;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.google.common.base.Strings;
import com.pspace.ifs.ksan.libs.config.AgentConfig;

/**
 * OSD 접속 인증 (KVE-2026-3881).
 *
 * 요청마다 다음 순서로 주고받는다.
 *   클라이언트 -> OSD : 프레임("AU")
 *   OSD -> 클라이언트 : 난수 32바이트
 *   클라이언트 -> OSD : 프레임(헤더) + HMAC-SHA256(키, 문맥 | 난수 | 헤더) 32바이트
 * 프레임은 기존 형식과 같다: 1바이트(자릿수) + 길이(ASCII 숫자) + 내용.
 *
 * 키는 모든 노드가 같은 값을 갖는 ksanAgent.conf 의 PortalApiKey 에서 만든다. 키 자체는 전송하지 않는다.
 * 본문은 서명하지 않고 암호화도 하지 않으므로, OSD 포트는 내부망에서만 열어야 한다.
 */
public class OsdAuth {
	public static final String HELLO = "AU";
	public static final int HELLO_MAX_LENGTH = 16;
	public static final int NONCE_LENGTH = 32;
	public static final int MAC_LENGTH = 32;
	public static final int TIMEOUT_MS = 10000;

	private static final String ALGORITHM = "HmacSHA256";
	private static final byte[] KEY_LABEL = "ksan-osd-auth-key-v1".getBytes(StandardCharsets.UTF_8);
	private static final byte[] HEADER_LABEL = "ksan-osd-header-v1".getBytes(StandardCharsets.UTF_8);
	private static final int MAX_LENGTH_DIGITS = 8;
	private static final SecureRandom RANDOM = new SecureRandom();

	private OsdAuth() {
	}

	/** 인증 절차를 거쳐 요청 헤더를 보낸다. OSD 에 요청을 보내는 곳은 모두 이 함수를 쓴다. */
	public static void sendHeader(Socket socket, String header) throws IOException {
		byte[] headerBytes = header.getBytes(StandardCharsets.UTF_8);

		socket.getOutputStream().write(frame(HELLO.getBytes(StandardCharsets.UTF_8)));
		socket.getOutputStream().flush();

		byte[] nonce;
		int oldTimeout = socket.getSoTimeout();
		socket.setSoTimeout(TIMEOUT_MS);
		try {
			nonce = readFully(socket.getInputStream(), NONCE_LENGTH);
		} catch (EOFException e) {
			throw new IOException("OSD closed the connection during authentication. check OSD version : " + socket.getRemoteSocketAddress(), e);
		} finally {
			socket.setSoTimeout(oldTimeout);
		}

		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.write(frame(headerBytes));
		out.write(sign(nonce, headerBytes));
		socket.getOutputStream().write(out.toByteArray());
		socket.getOutputStream().flush();
	}

	public static byte[] newNonce() {
		byte[] nonce = new byte[NONCE_LENGTH];
		RANDOM.nextBytes(nonce);
		return nonce;
	}

	public static boolean verify(byte[] nonce, byte[] header, byte[] mac) throws IOException {
		return MessageDigest.isEqual(sign(nonce, header), mac);
	}

	/** 자릿수 바이트(digits)를 이미 읽은 상태에서 프레임의 나머지를 읽는다. */
	public static byte[] readFrame(InputStream in, int digits, int maxLength) throws IOException {
		if (digits < 1 || digits > MAX_LENGTH_DIGITS) {
			throw new IOException("invalid frame length digits : " + digits);
		}
		int length = 0;
		for (byte b : readFully(in, digits)) {
			if (b < '0' || b > '9') {
				throw new IOException("invalid frame length");
			}
			length = length * 10 + (b - '0');
		}
		if (length < 1 || length > maxLength) {
			throw new IOException("invalid frame length : " + length);
		}
		return readFully(in, length);
	}

	public static byte[] readFully(InputStream in, int length) throws IOException {
		byte[] buffer = in.readNBytes(length);
		if (buffer.length != length) {
			throw new EOFException("read length is not equal to length : " + buffer.length + " != " + length);
		}
		return buffer;
	}

	private static byte[] frame(byte[] body) {
		byte[] length = Integer.toString(body.length).getBytes(StandardCharsets.UTF_8);
		byte[] frame = new byte[1 + length.length + body.length];
		frame[0] = (byte)length.length;
		System.arraycopy(length, 0, frame, 1, length.length);
		System.arraycopy(body, 0, frame, 1 + length.length, body.length);
		return frame;
	}

	private static byte[] sign(byte[] nonce, byte[] header) throws IOException {
		String portalKey = AgentConfig.getInstance().getPortalKey();
		if (Strings.isNullOrEmpty(portalKey)) {
			throw new IOException("PortalApiKey is empty. OSD authentication is not available.");
		}
		byte[] key = hmac(portalKey.getBytes(StandardCharsets.UTF_8), KEY_LABEL);
		return hmac(key, HEADER_LABEL, nonce, header);
	}

	private static byte[] hmac(byte[] key, byte[]... parts) throws IOException {
		try {
			Mac mac = Mac.getInstance(ALGORITHM);
			mac.init(new SecretKeySpec(key, ALGORITHM));
			for (byte[] part : parts) {
				mac.update(part);
			}
			return mac.doFinal();
		} catch (GeneralSecurityException e) {
			throw new IOException(e);
		}
	}
}
