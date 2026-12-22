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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map.Entry;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.base.Strings;
import com.google.common.base.Optional;
import com.google.common.io.BaseEncoding;
import com.google.common.io.ByteStreams;
import com.google.common.net.HostAndPort;
import com.google.common.net.HttpHeaders;
import com.pspace.ifs.ksan.gw.data.DataPostObject;
import com.pspace.ifs.ksan.gw.exception.GWErrorCode;
import com.pspace.ifs.ksan.gw.exception.GWException;
import com.pspace.ifs.ksan.gw.identity.S3Parameter;
import com.pspace.ifs.ksan.gw.identity.S3User;
import com.pspace.ifs.ksan.gw.object.objmanager.ObjManagers;
import com.pspace.ifs.ksan.libs.PrintStack;
import com.pspace.ifs.ksan.libs.Constants;
import com.pspace.ifs.ksan.gw.utils.S3UserManager;
import com.pspace.ifs.ksan.gw.utils.GWConstants;
import com.pspace.ifs.ksan.gw.utils.GWUtils;
import com.pspace.ifs.ksan.gw.utils.S3RegionManager;
import com.pspace.ifs.ksan.gw.utils.GWPortal;
import com.pspace.ifs.ksan.objmanager.Bucket;
import com.pspace.ifs.ksan.objmanager.ObjManager;
import com.pspace.ifs.ksan.objmanager.ObjManagerException.ResourceNotFoundException;

public class S3Signing {
	private static final Logger logger = LoggerFactory.getLogger(S3Signing.class);
	/** 이 크기까지는 본문을 메모리에 올려 해시를 확인한다. */
	private static final long MAX_BUFFERED_PAYLOAD = 1048576;
	private static final String SHA_256 = "SHA-256";
	S3Parameter s3Parameter;
	
	public S3Signing(S3Parameter s3Parameter) {
		this.s3Parameter = new S3Parameter(s3Parameter);
	}
	
	private boolean ishasDateHeader(HttpServletRequest request) {
		for (String headerName : Collections.list(request.getHeaderNames())) {
			if (headerName.equalsIgnoreCase(HttpHeaders.DATE)) {
				return true;
			} 
		}

		return false;
	}

	private boolean ishasXAmzDateHeader(HttpServletRequest request) {
		for (String headerName : Collections.list(request.getHeaderNames())) {

			if (headerName.equalsIgnoreCase(GWConstants.X_AMZ_DATE)) {
				// why x-amz-date name exist,but value is null?
				if ("".equals(request.getHeader(GWConstants.X_AMZ_DATE)) || request.getHeader(GWConstants.X_AMZ_DATE) == null) {
					logger.info(GWConstants.LOG_S3SIGNING_HAVE_DATE);
				} else {
					return true;
				}
			}
		}

		return false;
	}

	public S3Parameter publicvalidation() throws GWException {
		String uri = s3Parameter.getRequest().getRequestURI();
		String hostHeader = s3Parameter.getRequest().getHeader(HttpHeaders.HOST);
		String preuri = uriReconstructer(uri, hostHeader, Optional.fromNullable(s3Parameter.getVirtualHost()));

		String bucket;
		String[] path = null;
		if(preuri.startsWith(GWConstants.SLASH_WEBSITE)) {
			path = preuri.split(GWConstants.SLASH, 4);
			bucket = path[2];
			s3Parameter.setWebsite(true);
		} else {
			path = preuri.split(GWConstants.SLASH, 3);
			bucket = path[1];
			s3Parameter.setWebsite(false);
		}

		for (int i = 0; i < path.length; i++) {
			try {
				path[i] = URLDecoder.decode(path[i], Constants.CHARSET_UTF_8);
			} catch (UnsupportedEncodingException e) {
				PrintStack.logging(logger, e);
				throw new GWException(GWErrorCode.SERVER_ERROR, GWConstants.LOG_S3SIGNING_UNSUPPORT_ENCODING_LANGUAGE, s3Parameter);
			}
		}

		if(preuri.startsWith(GWConstants.SLASH_WEBSITE)) {
			path = preuri.split(GWConstants.SLASH, 4);
		} else {
			path = preuri.split(GWConstants.SLASH, 3);
		}

		Bucket bucketInfo = null;
		ObjManager objManager = null;
		try {
			objManager = ObjManagers.getInstance().getObjManager();
			bucketInfo = objManager.getBucket(bucket);
		} catch (ResourceNotFoundException e) {
			logger.info("bucket({}) is not fount in the db", bucket);
			throw new GWException(GWErrorCode.NO_SUCH_BUCKET, s3Parameter);
		} catch (SQLException e) {
			PrintStack.logging(logger, e);
		} catch (Exception e) {
			PrintStack.logging(logger, e);
		}

		if (bucketInfo == null) {
			throw new GWException(GWErrorCode.INVALID_ACCESS_KEY_ID, s3Parameter);
		}

		S3User user = S3UserManager.getInstance().getUserById(bucketInfo.getUserId());
		if (user == null) {
			throw new GWException(GWErrorCode.INVALID_ACCESS_KEY_ID, s3Parameter);
		}

		s3Parameter.setUser(user);

		if (s3Parameter.isWebsite()) {
			String[] enhancepath = new String[path.length - 1];
			for (int i = 0; i < path.length; i++) {
				if (i == 0) {
					enhancepath[i] = path[i];
					continue;
				}
	
				if (i == 1) {
					continue;
				}
	
				enhancepath[i - 1] = path[i];
				logger.debug(GWConstants.LOG_S3SIGNING_ENHANCE_PATH, i, enhancepath[i]);
			}
			// s3Parameter.path = enhancepath;
		} else {
			// s3Parameter.path = path;
		}

		return new S3Parameter(s3Parameter);
	}
	
	public S3Parameter validation(boolean isAdmin) throws GWException {
		boolean hasDateHeader = ishasDateHeader(s3Parameter.getRequest());
		boolean hasXAmzDateHeader = ishasXAmzDateHeader(s3Parameter.getRequest());

		boolean haveBothDateHeader = false;
		if (hasDateHeader && hasXAmzDateHeader) {
			haveBothDateHeader = true;
		}
		
		String uri = s3Parameter.getURI();
		String hostHeader = s3Parameter.getRequest().getHeader(HttpHeaders.HOST);
		boolean headernull = false;
		
		if (!hasDateHeader && !hasXAmzDateHeader && s3Parameter.getRequest().getParameter(GWConstants.X_AMZ_DATE) == null && s3Parameter.getRequest().getParameter(GWConstants.EXPIRES) == null) {
			logger.error(GWConstants.LOG_S3SIGNING_SIGNATURE_OR_AUTH_HEADER_NULL, uri);
			throw new GWException(GWErrorCode.ACCESS_DENIED, GWConstants.LOG_S3SIGNING_AWS_REQUIRES_VALID_DATE, s3Parameter);
		}
		
		String[] path = uri.split(GWConstants.SLASH, 3);
		for (int i = 0; i < path.length; i++) {
			try {
				path[i] = URLDecoder.decode(path[i], Constants.CHARSET_UTF_8);
			} catch (UnsupportedEncodingException e) {
				throw new GWException(GWErrorCode.SERVER_ERROR, GWConstants.LOG_S3SIGNING_UNSUPPORT_ENCODING_LANGUAGE, s3Parameter);
			}
		}
		
		S3AuthorizationHeader authHeader = null;
		String headerAuthorization = s3Parameter.getRequest().getHeader(HttpHeaders.AUTHORIZATION);
		boolean presignedUrl = false;

		if (headerAuthorization == null) {
			String algorithm = s3Parameter.getRequest().getParameter(GWConstants.X_AMZ_ALGORITHM);

			if (algorithm == null) { //v2 query
				String identity = s3Parameter.getRequest().getParameter(GWConstants.AWS_ACCESS_KEY_ID);
				String signature = s3Parameter.getRequest().getParameter(GWConstants.SIGNATURE);
				if (identity == null || signature == null) {
					logger.error(GWConstants.LOG_S3SIGNING_V2_SIGNATURE_NULL, uri);
					throw new GWException(GWErrorCode.ACCESS_DENIED, s3Parameter);
				}
				headerAuthorization = GWConstants.AWS_SPACE + identity + GWConstants.COLON + signature;
				headernull = true;
				presignedUrl = true;
			} else if (algorithm.equals(GWConstants.AWS4_HMAC_SHA256)) { //v4 query
				String credential = s3Parameter.getRequest().getParameter(GWConstants.X_AMZ_CREDENTIAL);
				String signedHeaders = s3Parameter.getRequest().getParameter(GWConstants.X_AMZ_SIGNEDHEADERS);
				String signature = s3Parameter.getRequest().getParameter(GWConstants.X_AMZ_SIGNATURE);
				if (credential == null || signedHeaders == null || signature == null) {
					logger.error(GWConstants.LOG_S3SIGNING_V4_CREDENTIAL_NULL, uri);
					throw new GWException(GWErrorCode.ACCESS_DENIED, s3Parameter);
				}
				headerAuthorization = GWConstants.AWS4_HMAC_SHA256 +
						GWConstants.SIGN_CREDENTIAL + credential +
						GWConstants.SIGN_REQEUEST_SIGNED_HEADERS + signedHeaders +
						GWConstants.SIGN_SIGNATURE + signature;
				headernull = true;
				presignedUrl = true;
			} else {
				logger.error(GWConstants.LOG_S3SIGNING_UNKNOWN_ALGORITHM_VALUE, algorithm);
				throw new IllegalArgumentException(GWConstants.LOG_S3SIGNING_UNKNOWN_ALGORITHM + algorithm);
			}
		}

		logger.debug("headerAuthorization : {}", headerAuthorization);
		
		try {
			authHeader = new S3AuthorizationHeader(headerAuthorization);
			//whether v2 or v4 (normal header and query)
			logger.debug(GWConstants.LOG_S3SIGNING_AUTH_HEADER, authHeader);
		} catch (IllegalArgumentException iae) {
			throw new GWException(GWErrorCode.INVALID_ARGUMENT, iae, s3Parameter);
		}
		
		String requestIdentity = authHeader.identity;
		
		if (requestIdentity == null) {
			logger.error(GWConstants.LOG_S3SIGNING_ACCESS_NULL);
			throw new GWException(GWErrorCode.INVALID_ACCESS_KEY_ID, s3Parameter);
		}

		String preuri = uriReconstructer(uri, hostHeader, Optional.fromNullable(null));

		S3User user = null;

		if (isAdmin) {
			user = S3RegionManager.getInstance().getUserInfoByKey(requestIdentity);
		} else {
			user = S3UserManager.getInstance().getUserByKey(requestIdentity);
		}
		
		if (user == null) {
			logger.error(GWConstants.LOG_S3SIGNING_USER_NULL);
			throw new GWException(GWErrorCode.INVALID_ACCESS_KEY_ID, s3Parameter);
		}

		logger.info(GWConstants.LOG_S3SIGNING_USER, user.getUserName());
		if (headernull) {
			headerAuthorization = null;
		}

		long dateSkew = 0; //date for timeskew check

		//v2 GET /s3proxy-1080747708/foo?AWSAccessKeyId=local-identity&Expires=
		//1510322602&Signature=UTyfHY1b1Wgr5BFEn9dpPlWdtFE%3D)
		//have no date
		boolean haveDate = true;

		AuthenticationType finalAuthType = null;
		if (authHeader.authenticationType == AuthenticationType.AWS_V2) {
			finalAuthType = AuthenticationType.AWS_V2;
		} else if ( authHeader.authenticationType == AuthenticationType.AWS_V4) {
			finalAuthType = AuthenticationType.AWS_V4;
		} else if (authHeader.authenticationType == AuthenticationType.GOOGLE) {
			finalAuthType = AuthenticationType.GOOGLE;
		} else {
			logger.error(GWConstants.LOG_S3SIGNING_AUTHENTICATION_NULL, uri);
			throw new GWException(GWErrorCode.ACCESS_DENIED, s3Parameter);
		}

		if (hasXAmzDateHeader) { //format diff between v2 and v4
			if (finalAuthType == AuthenticationType.AWS_V2) {
				logger.info(GWConstants.LOG_S3SIGNING_INTO_V2, s3Parameter.getRequest().getHeader(GWConstants.X_AMZ_DATE));
				dateSkew = s3Parameter.getRequest().getDateHeader(GWConstants.X_AMZ_DATE);
				dateSkew /= 1000;
				//case sensetive?
			} else if (finalAuthType == AuthenticationType.AWS_V4) {
				logger.info(GWConstants.LOG_S3SIGNING_INTO_V4, s3Parameter.getRequest().getHeader(GWConstants.X_AMZ_DATE));
				dateSkew = GWUtils.parseIso8601(s3Parameter.getRequest().getHeader(GWConstants.X_AMZ_DATE), s3Parameter);
			}
		} else if (s3Parameter.getRequest().getParameter(GWConstants.X_AMZ_DATE) != null) { // v4 query
			String dateString = s3Parameter.getRequest().getParameter(GWConstants.X_AMZ_DATE);
			dateSkew = GWUtils.parseIso8601(dateString, s3Parameter);
			logger.info(GWConstants.LOG_S3SIGNING_DATE, dateString);
		} else if (hasDateHeader) {
			try {
				dateSkew = s3Parameter.getRequest().getDateHeader(HttpHeaders.DATE);
				dateSkew /= 1000;
				logger.info(GWConstants.LOG_S3SIGNING_DATE_HEADER, dateSkew);
			} catch (IllegalArgumentException iae) {
				logger.info(GWConstants.LOG_S3SIGNING_ILLEGAL_DATE_SKEW, dateSkew);
				throw new GWException(GWErrorCode.ACCESS_DENIED, iae, s3Parameter);
			}				
		} else {
			haveDate = false;
		}
		
		String expiresString = s3Parameter.getRequest().getParameter(GWConstants.EXPIRES);
		if (expiresString != null) { // v2 query
			long expires = Long.parseLong(expiresString);
			long nowSeconds = System.currentTimeMillis() / 1000;
			logger.debug("nowSeconds({}), expires({})", nowSeconds, expires);
			if (nowSeconds >= expires) {
				logger.error(GWConstants.LOG_S3SIGNING_EXPIRES, expiresString);
				throw new GWException(GWErrorCode.ACCESS_DENIED, s3Parameter);
			}
		}

		String dateString = s3Parameter.getRequest().getParameter(GWConstants.X_AMZ_DATE);

		//from para v4 query
		expiresString = s3Parameter.getRequest().getParameter(GWConstants.X_AMZ_EXPIRES);
		if (dateString != null && expiresString != null) { //v4 query
			long date = GWUtils.parseIso8601(dateString, s3Parameter);
			long expires = Long.parseLong(expiresString);
			long nowSeconds = System.currentTimeMillis() / 1000;
			if (nowSeconds >= date + expires) {
				logger.error("nowSeconds({}), date({}), expires({})", nowSeconds, date, expires);
				throw new GWException(GWErrorCode.ACCESS_DENIED, GWConstants.LOG_S3SIGNING_HAS_EXPIRED, s3Parameter);
			}
		}
		
		if (haveDate) {
			GWUtils.isTimeSkewed(dateSkew, s3Parameter.getMaxTimeSkew(), s3Parameter);
		}
		
		String credential = user.getAccessSecret();
		String expectedSignature = null;
		String payloadHash = null;

		// When presigned url is generated, it doesn't consider service path
		//String uriForSigning = presignedUrl ? uri : uri;
		String uriForSigning = preuri;
		
		S3Signature s3Signature = new S3Signature();
		
		logger.info(GWConstants.LOG_S3SIGNING_URI, preuri);
		if (authHeader.hmacAlgorithm == null) { //v2
			if (authHeader.authenticationType == AuthenticationType.AWS_V2) {
				expectedSignature = s3Signature.createAuthorizationSignature(
					s3Parameter.getRequest(), uriForSigning, credential, presignedUrl, haveBothDateHeader);
			} else if (authHeader.authenticationType == AuthenticationType.GOOGLE) {
				expectedSignature = s3Signature.createAuthorizationSignatureGoogle(s3Parameter.getRequest(), uriForSigning, credential);
			} else {
				logger.error(GWConstants.LOG_S3SIGNING_AUTHENTICATION_NULL, authHeader.authenticationType);
				throw new GWException(GWErrorCode.ACCESS_DENIED, s3Parameter);
			}
		} else {
			String contentSha256 = s3Parameter.getRequest().getHeader(GWConstants.X_AMZ_CONTENT_SHA256);
			byte[] payload = null;
			boolean checkPayloadHash = false;

			if (s3Parameter.getRequest().getParameter(GWConstants.X_AMZ_ALGORITHM) != null) {
				payload = new byte[0];
			} else if (GWConstants.STREAMING_AWS4_HMAC_SHA256_PAYLOAD.equals(contentSha256)) {
				payload = new byte[0];
				s3Parameter.setInputStream(new ChunkedInputStream(s3Parameter.getInputStream()));
				logger.info("chunked input stream ...");
			} else if (GWConstants.UNSIGNED_PAYLOAD.equals(contentSha256)) {
				payload = new byte[0];
			} else {
				long contentLength = s3Parameter.getRequest().getContentLengthLong();
				if (GWConstants.METHOD_PUT.equals(s3Parameter.getRequest().getMethod()) && contentLength > MAX_BUFFERED_PAYLOAD) {
					// 큰 본문은 메모리에 올리지 않는다. 서명은 클라이언트가 보낸 해시로 먼저 확인하고,
					// 그 해시가 실제 본문과 맞는지는 본문을 읽는 동안 ContentSha256InputStream 이 확인한다.
					deferPayloadHash(contentSha256, contentLength);
				} else {
					try {
						payload = ByteStreams.toByteArray(ByteStreams.limit(s3Parameter.getInputStream(), MAX_BUFFERED_PAYLOAD + 1));
					} catch (IOException e) {
						PrintStack.logging(logger, e);
						throw new GWException(GWErrorCode.BAD_REQUEST, e, s3Parameter);
					}
					s3Parameter.setInputStream(new ByteArrayInputStream(payload));
					checkPayloadHash = contentSha256 != null;
				}
			}

			try {
				expectedSignature = createSignatureV4(s3Signature, authHeader, payload, uriForSigning, credential);

				// uri 는 겹친 슬래시를 하나로 줄인 값이다. 클라이언트가 "//" 가 든 키를 보낸 대로 서명했으면 원래 URI 로 확인한다.
				String rawUri = s3Parameter.getRequest().getRequestURI();
				if (!uriForSigning.equals(rawUri) && !GWUtils.constantTimeEquals(expectedSignature, authHeader.signature)) {
					expectedSignature = createSignatureV4(s3Signature, authHeader, payload, rawUri, credential);
				}

				if (checkPayloadHash) {
					payloadHash = BaseEncoding.base16().lowerCase().encode(MessageDigest.getInstance(SHA_256).digest(payload));
				}
			} catch (InvalidKeyException | NoSuchAlgorithmException e) {
				PrintStack.logging(logger, e);
				throw new GWException(GWErrorCode.INVALID_ARGUMENT, e, s3Parameter);
			} catch (IOException e) {
				PrintStack.logging(logger, e);
				throw new GWException(GWErrorCode.INVALID_ARGUMENT, e, s3Parameter);
			}
		}

		if (!GWUtils.constantTimeEquals(expectedSignature, authHeader.signature)) {
			logger.error(GWConstants.LOG_S3SIGNING_FAILED_VALIDATE_EXPECT_AND_AUTH_HEADER, expectedSignature, authHeader.signature);
			logger.error("authorization:{}, requestURI:{}", s3Parameter.getAuthorization(), s3Parameter.getRequestURI());
			throw new GWException(GWErrorCode.SIGNATURE_DOES_NOT_MATCH, s3Parameter);
		}

		if (payloadHash != null && !payloadHash.equalsIgnoreCase(s3Parameter.getRequest().getHeader(GWConstants.X_AMZ_CONTENT_SHA256))) {
			logger.error("x-amz-content-sha256 does not match the body. requestURI:{}", s3Parameter.getRequestURI());
			throw new GWException(GWErrorCode.X_AMZ_CONTENT_S_H_A_256_MISMATCH, s3Parameter);
		}
		
		s3Parameter.setUser(user);
		
		return new S3Parameter(s3Parameter);
	}
	
	private String createSignatureV4(S3Signature s3Signature, S3AuthorizationHeader authHeader, byte[] payload, String uri, String credential)
			throws InvalidKeyException, IOException, NoSuchAlgorithmException, GWException {
		String signature = s3Signature.createAuthorizationSignatureV4(
				s3Parameter.getRequest(), authHeader, payload, uri, credential);
		if (GWUtils.constantTimeEquals(signature, authHeader.signature)) {
			return signature;
		}

		// 프록시가 X-Forwarded-For 를 바꿨는데 클라이언트가 그 헤더를 서명에 넣은 경우
		String xffValue = s3Parameter.getRequest().getHeader(GWConstants.X_FORWARDED_FOR);
		if (!Strings.isNullOrEmpty(xffValue)) {
			String[] xffs = GWUtils.xffncr(xffValue.split(GWConstants.COMMA));
			if (xffs.length < 4) {
				for (String xff : xffs) {
					signature = s3Signature.createAuthorizationSignatureV4XFF(
							s3Parameter.getRequest(), authHeader, payload, uri, credential, xff, s3Parameter);
					if (GWUtils.constantTimeEquals(signature, authHeader.signature)) {
						break;
					}
				}
			}
		}
		return signature;
	}

	/** 본문을 읽는 동안 서명된 해시와 비교하도록 입력 스트림을 바꾼다. */
	private void deferPayloadHash(String contentSha256, long contentLength) throws GWException {
		if (Strings.isNullOrEmpty(contentSha256)) {
			throw new GWException(GWErrorCode.INVALID_REQUEST, "Missing required header for this request: x-amz-content-sha256", s3Parameter);
		}
		if (!contentSha256.matches("[0-9a-fA-F]{64}")) {
			throw new GWException(GWErrorCode.INVALID_ARGUMENT, "x-amz-content-sha256 is not supported: " + contentSha256, s3Parameter);
		}
		try {
			s3Parameter.setInputStream(new ContentSha256InputStream(s3Parameter.getInputStream(), contentSha256, contentLength));
		} catch (NoSuchAlgorithmException e) {
			throw new GWException(GWErrorCode.SERVER_ERROR, e, s3Parameter);
		}
	}

	public String uriReconstructer(String uri, String hostHeader, Optional<String> virtualHost) {
		if (hostHeader != null && virtualHost.isPresent()) {
			hostHeader = HostAndPort.fromString(hostHeader).getHost();
			String virtualHostSuffix = GWConstants.POINT + virtualHost.get();
			if (!hostHeader.equals(virtualHost.get())) {
				if (hostHeader.endsWith(virtualHostSuffix)) {
					String bucket = hostHeader.substring(0, hostHeader.length() - virtualHostSuffix.length());
					uri = GWConstants.SLASH + bucket + uri;
				} else {
					String bucket = hostHeader.toLowerCase();
					uri = GWConstants.SLASH + bucket + uri;
				}

				if (hostHeader.endsWith(GWConstants.POINT_WEBSIZE_POINT + virtualHostSuffix)) {
					String bucket = hostHeader.substring(0, hostHeader.length() - virtualHostSuffix.length());
					uri = GWConstants.SLASH_WEBSITE_SLASH + bucket + uri;
				} else {
					String bucket = hostHeader.toLowerCase();
					uri = GWConstants.SLASH_WEBSITE_SLASH + bucket + uri;
				}
			}
		}

		return uri;
	}

	private static byte[] hmac(String algorithm, byte[] data, byte[] key) {
        try {
            Mac mac = Mac.getInstance(algorithm);
            mac.init(new SecretKeySpec(key, algorithm));
            return mac.doFinal(data);
        } catch (InvalidKeyException | NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }
	
	public S3Parameter validatePost(DataPostObject dataPostObject) throws GWException {
		String uri = s3Parameter.getRequest().getRequestURI();
		
		String headerAuthorization = null;
		S3AuthorizationHeader authHeader = null;
		boolean signatureVersion4;

		if(dataPostObject.getAlgorithm() == null) {
			if( dataPostObject.getAccessKey() == null || dataPostObject.getSignature() == null) {
				logger.error(GWConstants.LOG_S3SIGNING_V2_SIGNATURE_NULL, uri);
				throw new GWException(GWErrorCode.ACCESS_DENIED, s3Parameter);
			}
			signatureVersion4 = false;
			headerAuthorization = GWConstants.AWS_SPACE + dataPostObject.getAccessKey() + GWConstants.COLON + dataPostObject.getSignature();
		} else if ( dataPostObject.getAlgorithm().equals(GWConstants.AWS4_HMAC_SHA256)) {
			if( dataPostObject.getAccessKey() == null || dataPostObject.getSignature() == null) {
				logger.error(GWConstants.LOG_S3SIGNING_V4_SIGNATURE_NULL, uri);
				throw new GWException(GWErrorCode.ACCESS_DENIED, s3Parameter);
			}
			signatureVersion4 = true;
			headerAuthorization = GWConstants.AWS4_HMAC_SHA256 + GWConstants.SIGN_CREDENTIAL + dataPostObject.getAccessKey() +
			GWConstants.SIGN_SIGNATURE + dataPostObject.getSignature();
		} else {
			logger.error(GWConstants.LOG_S3SIGNING_UNKNOWN_ALGORITHM_VALUE, dataPostObject.getAlgorithm());
            throw new GWException(GWErrorCode.BAD_REQUEST, s3Parameter);
        }

		try {
			authHeader = new S3AuthorizationHeader(headerAuthorization);
			//whether v2 or v4 (normal header and query)
			logger.debug(GWConstants.LOG_S3SIGNING_AUTH_HEADER, authHeader);
		} catch (IllegalArgumentException iae) {
			PrintStack.logging(logger, iae);
			throw new GWException(GWErrorCode.INVALID_ARGUMENT, iae, s3Parameter);
		}

		String requestIdentity = authHeader.identity;
		
		if(requestIdentity == null) {
			logger.error(GWConstants.LOG_S3SIGNING_ACCESS_NULL);
			throw new GWException(GWErrorCode.INVALID_ACCESS_KEY_ID, s3Parameter);
		}
		
		// S3User user = GWUtils.getDBInstance().getIdentity(requestIdentity, s3Parameter);
		// if (user == null) {
		// 	logger.error(GWConstants.LOG_S3SIGNING_USER_NULL);
		// 	throw new GWException(GWErrorCode.INVALID_ACCESS_KEY_ID, s3Parameter);
		// }
		S3User user = S3UserManager.getInstance().getUserByKey(requestIdentity);
		if (user == null) {
			logger.error(GWConstants.LOG_S3SIGNING_USER_NULL);
			throw new GWException(GWErrorCode.INVALID_ACCESS_KEY_ID, s3Parameter);
			// String userId = S3UserManager.getInstance().findUserIdWithAccessKey(requestIdentity);
			// if (userId == null) {
			// 	logger.error(GWConstants.LOG_S3SIGNING_USER_NULL);
			// 	throw new GWException(GWErrorCode.INVALID_ACCESS_KEY_ID, s3Parameter);
			// } else {
			// 	user = GWPortal.getInstance().getS3User(userId);
			// 	if (user == null) {
			// 		logger.error(GWConstants.LOG_S3SIGNING_USER_NULL);
			// 		throw new GWException(GWErrorCode.INVALID_ACCESS_KEY_ID, s3Parameter);
			// 	} else {
			// 		S3UserManager.getInstance().addUser(user);
			// 	}
			// }
		}

		// Entry<String, S3User> provider = s3Parameter.locator.locateIdentity(requestIdentity);
		// if(provider == null) {
		// 	user = s3DB.getIdentity(requestIdentity, s3Parameter);
			
		// 	if(user == null) {
		// 		logger.error(GWConstants.LOG_S3SIGNING_ACCESS_NULL);
		// 		throw new GWException(GWErrorCode.INVALID_ACCESS_KEY_ID, s3Parameter);
		// 	}
			
		// 	try {
		// 		ip.locator.addIdentity(requestIdentity, user.credential, user);
		// 	} catch (Exception e) {
		// 		logger.error(GWConstants.LOG_S3SIGNING_ACCESS_NULL);
		// 		throw new GWException(GWErrorCode.INVALID_ACCESS_KEY_ID, s3Parameter);
		// 	}
			
		// 	Entry<String, S3Volume> Volume = ip.locator.locateVolume(user.Volume);
		// 	if(Volume == null) {
		// 		S3Volume Vol = s3DB.getVolume(user.Volume, s3Parameter);
		// 		if(Vol == null) {
		// 			logger.error("Volume is null (Invalid access key)");
		// 			throw new GWException(GWErrorCode.INVALID_ACCESS_KEY_ID, s3Parameter);
		// 		}
				
		// 		ip.locator.addVolume(Vol.volume, Vol.password);
		// 	} else {
		// 		if (s3Parameter.locator.checkVolume(user.Volume) < 0 ) {
		// 			logger.error("Volume is null (Invalid access key)");
		// 			throw new GWException(GWErrorCode.INVALID_ACCESS_KEY_ID, s3Parameter);
		// 		}
		// 	}
		// } else {
		// 	user = provider.getValue();
		// }

		if (dataPostObject.getExpiration() != null) {
			long dateSkew = GWUtils.parseTimeExpire(dataPostObject.getExpiration(), s3Parameter);
			if (dateSkew < 0) {
				throw new GWException(GWErrorCode.ACCESS_DENIED, s3Parameter);
			}
			
			long now = System.currentTimeMillis() / 1000;

			logger.info(GWConstants.LOG_S3SIGNING_MATCH_TIME, now, dateSkew );
			if (now > dateSkew) {
				logger.error(GWConstants.LOG_S3SIGNING_TIME_EXPIRED, dateSkew, now);
				throw new GWException(GWErrorCode.REQUEST_TIME_TOO_SKEWED, s3Parameter);
			}
		} else {
			throw new GWException(GWErrorCode.ACCESS_DENIED, s3Parameter);
		}

		if (signatureVersion4) {
            byte[] kSecret = (GWConstants.AWS4 + user.getAccessSecret()).getBytes(StandardCharsets.UTF_8);
            byte[] kDate = hmac(GWConstants.HMACSHA256, authHeader.getDate().getBytes(StandardCharsets.UTF_8), kSecret);
            byte[] kRegion = hmac(GWConstants.HMACSHA256, authHeader.getRegion().getBytes(StandardCharsets.UTF_8), kDate);
            byte[] kService = hmac(GWConstants.HMACSHA256, authHeader.getService().getBytes(StandardCharsets.UTF_8), kRegion);
            byte[] kSigning = hmac(GWConstants.HMACSHA256, GWConstants.AWS4_REQUEST.getBytes(StandardCharsets.UTF_8), kService);
            String expectedSignature = BaseEncoding.base16().lowerCase().encode(
                    hmac(GWConstants.HMACSHA256, dataPostObject.getPolicy().getBytes(StandardCharsets.UTF_8), kSigning));
            if (!GWUtils.constantTimeEquals(dataPostObject.getSignature(), expectedSignature)) {
                logger.error(GWConstants.LOG_S3SIGNING_FAILED_VALIDATE_EXPECT_AND_AUTH_HEADER, expectedSignature, dataPostObject.getSignature() );
				throw new GWException(GWErrorCode.SIGNATURE_DOES_NOT_MATCH, s3Parameter);
            }
        } else {
			String expectedSignature = Base64.getEncoder().encodeToString(
                    hmac(GWConstants.HMACSHA1, dataPostObject.getPolicy().getBytes(StandardCharsets.UTF_8),
                            user.getAccessSecret().getBytes(StandardCharsets.UTF_8)));
            if (!GWUtils.constantTimeEquals(dataPostObject.getSignature(), expectedSignature)) {
                logger.error(GWConstants.LOG_S3SIGNING_FAILED_VALIDATE_EXPECT_AND_AUTH_HEADER, expectedSignature, dataPostObject.getSignature() );
				throw new GWException(GWErrorCode.SIGNATURE_DOES_NOT_MATCH, s3Parameter);
            }
		}
		
		// s3Parameter.s3Property = GWUtils.getS3Property();
		s3Parameter.setUser(user);
		return new S3Parameter(s3Parameter);
	}
}
