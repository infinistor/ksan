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
package com.pspace.ifs.ksan.gw.sign;

import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import com.google.common.io.BaseEncoding;

/**
 * 큰 본문을 메모리에 올리지 않고, 읽히는 동안 SHA-256 을 계산해 서명된 x-amz-content-sha256 과 비교한다.
 * <p>Content-Length 만큼 읽힌 순간에 비교하고, 다르면 마지막 데이터를 넘기지 않고
 * {@link ContentSha256MismatchException} 을 던진다. 읽는 쪽이 EOF 까지 읽지 않고 길이만큼만 읽어도 확인된다.
 * 한 번 실패하면 그 뒤의 read 도 계속 실패한다.</p>
 */
public class ContentSha256InputStream extends FilterInputStream {
    private final String expected;
    private final long contentLength;
    private final MessageDigest digest;
    private long total = 0L;
    private boolean verified = false;
    private IOException failure = null;

    public ContentSha256InputStream(InputStream is, String expectedHex, long contentLength)
            throws NoSuchAlgorithmException {
        super(is);
        this.expected = expectedHex;
        this.contentLength = contentLength;
        this.digest = MessageDigest.getInstance("SHA-256");
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n < 0 ? -1 : one[0] & 0xFF;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (failure != null) {
            throw failure;
        }
        int n = in.read(b, off, len);
        if (n > 0) {
            digest.update(b, off, n);
            total += n;
        }
        if (!verified && (n < 0 || total >= contentLength)) {
            verify();
        }
        return n;
    }

    private void verify() throws IOException {
        if (total < contentLength) {
            // 클라이언트가 본문을 다 보내지 않고 끊었다.
            failure = new EOFException("Unexpected end of stream: " + total + "/" + contentLength);
            throw failure;
        }
        String computed = BaseEncoding.base16().lowerCase().encode(digest.digest());
        if (!computed.equalsIgnoreCase(expected)) {
            failure = new ContentSha256MismatchException(expected, computed);
            throw failure;
        }
        verified = true;
    }

    /** 건너뛴 바이트도 해시에 들어가야 하므로 읽어서 버린다. */
    @Override
    public long skip(long n) throws IOException {
        byte[] buf = new byte[8192];
        long skipped = 0L;
        while (skipped < n) {
            int r = read(buf, 0, (int) Math.min(buf.length, n - skipped));
            if (r < 0) {
                break;
            }
            skipped += r;
        }
        return skipped;
    }

    @Override
    public boolean markSupported() {
        return false;
    }

    @Override
    public synchronized void mark(int readlimit) {
        // reset 하면 해시가 어긋나므로 지원하지 않는다.
    }

    @Override
    public synchronized void reset() throws IOException {
        throw new IOException("mark/reset not supported");
    }
}
