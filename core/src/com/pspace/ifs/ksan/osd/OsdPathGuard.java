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
package com.pspace.ifs.ksan.osd;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

import com.pspace.ifs.ksan.libs.data.OsdData;
import com.pspace.ifs.ksan.osd.utils.OSDConfig;
import com.pspace.ifs.ksan.osd.utils.OSDConstants;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 요청에 담긴 경로가 등록된 디스크 안인지 확인한다 (KVE-2026-3881).
 *
 * 허용 범위는 포털에 등록된 디스크 경로와, 캐시를 쓸 때 "캐시 경로 + 디스크 경로"이다.
 * 캐시 모드에서는 디스크 안의 객체가 캐시를 가리키는 심볼릭 링크이므로 링크를 풀지 않고 문자열로 비교한다.
 */
public class OsdPathGuard {
    private static final Logger logger = LoggerFactory.getLogger(OsdPathGuard.class);
    private static final Pattern SAFE_NAME = Pattern.compile("[0-9A-Za-z._-]+");
    private static final int OBJID_MIN_LENGTH = 4;

    // 갱신 중에 빈 목록이 보이지 않도록 통째로 바꾼다.
    private static volatile Set<String> diskPaths = Set.of();

    private OsdPathGuard() {
    }

    public static void setDiskPaths(Collection<String> paths) {
        Set<String> normalized = new HashSet<String>();
        for (String path : paths) {
            String disk = normalize(path);
            if (disk == null || disk.isEmpty()) {
                logger.error("ignore invalid disk path : {}", path);
                continue;
            }
            normalized.add(disk);
        }
        diskPaths = Set.copyOf(normalized);
        logger.info("allowed disk paths : {}", diskPaths);
    }

    /** 명령별로 경로와 이름을 확인한다. 하나라도 어긋나면 false. */
    public static boolean isAllowed(String[] headers) {
        switch (headers[0]) {
        case OsdData.GET_EC_PART:
        case OsdData.PUT_EC_PART:
        case OsdData.DELETE_EC_PART:
        case OsdData.DELETE_REPLICA:
        case OsdData.GET_PART:
            return headers.length > OsdData.PATH_INDEX && isAllowedFile(headers[OsdData.PATH_INDEX]);

        case OsdData.GET:
        case OsdData.PUT:
        case OsdData.PUT_RANGE:
        case OsdData.DELETE:
        case OsdData.GET_MULTIPART:
        case OsdData.COMPLETE_MULTIPART:
            return isAllowedObject(headers) && isSafeNames(headers, OsdData.VERSIONID_INDEX);

        case OsdData.PART:
            return isAllowedObject(headers) && isSafeNames(headers, OsdData.UPLOAD_KEY_INDEX, OsdData.PART_NO_INDEX);

        case OsdData.DELETE_PART:
            return isAllowedObject(headers) && isSafeNames(headers, OsdData.PART_DELETE_UPLOADID_INDEX, OsdData.PART_DELETE_PARTNUMBER_INDEX);

        case OsdData.COPY:
            // 대상 디스크는 이 서버의 디스크일 때만 Worker.copy() 에서 확인한다. 다른 서버면 그쪽 OSD 가 확인한다.
            return isAllowedObject(headers)
                && isSafeNames(headers, OsdData.VERSIONID_INDEX, OsdData.DEST_VERSIONID_INDEX)
                && isSafeObjId(headers[OsdData.DEST_OBJID_INDEX]);

        case OsdData.ABORT_MULTIPART:
            if (!isAllowedObject(headers) || headers.length <= OsdData.ABORT_MULTIPART_PARTNOS) {
                return false;
            }
            for (String partNo : headers[OsdData.ABORT_MULTIPART_PARTNOS].split(OSDConstants.COMMA)) {
                if (!isSafeName(partNo)) {
                    return false;
                }
            }
            return true;

        case OsdData.PART_COPY:
        case OsdData.STOP:
            // 파일을 건드리지 않는 명령
            return true;

        default:
            return false;
        }
    }

    /** 등록된 디스크 경로 자체인지 */
    public static boolean isAllowedDisk(String path) {
        String normalized = normalize(path);
        if (normalized == null) {
            return false;
        }
        return diskPaths.contains(normalized) || diskPaths.contains(removeCachePath(normalized));
    }

    /** 등록된 디스크 경로 아래의 파일인지 */
    public static boolean isAllowedFile(String path) {
        String normalized = normalize(path);
        if (normalized == null) {
            return false;
        }
        return isUnderDisk(normalized) || isUnderDisk(removeCachePath(normalized));
    }

    private static boolean isUnderDisk(String path) {
        for (String disk : diskPaths) {
            if (path.startsWith(disk + "/")) {
                return true;
            }
        }
        return false;
    }

    private static String removeCachePath(String path) {
        if (OSDConfig.getInstance().isCacheDiskpath()) {
            String cache = normalize(OSDConfig.getInstance().getCacheDiskpath());
            if (cache != null && !cache.isEmpty() && path.startsWith(cache + "/")) {
                return path.substring(cache.length());
            }
        }
        return path;
    }

    private static boolean isAllowedObject(String[] headers) {
        return headers.length > OsdData.OBJID_INDEX
            && isAllowedDisk(headers[OsdData.PATH_INDEX])
            && isSafeObjId(headers[OsdData.OBJID_INDEX]);
    }

    private static boolean isSafeObjId(String objId) {
        return objId.length() >= OBJID_MIN_LENGTH && isSafeName(objId);
    }

    private static boolean isSafeNames(String[] headers, int... indexes) {
        for (int index : indexes) {
            // versionId 는 비어 있을 수 있다.
            if (headers.length <= index || !(headers[index].isEmpty() || isSafeName(headers[index]))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSafeName(String name) {
        return SAFE_NAME.matcher(name).matches() && !name.contains("..");
    }

    /** "/a//b/./c/" 를 "/a/b/c" 로 바꾼다. 절대 경로가 아니거나 ".." 이 있으면 null. */
    private static String normalize(String path) {
        if (path == null || !path.startsWith("/") || path.indexOf('\0') >= 0) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (String name : path.split("/")) {
            if (name.isEmpty() || name.equals(".")) {
                continue;
            }
            if (name.equals("..")) {
                return null;
            }
            sb.append('/').append(name);
        }
        return sb.toString();
    }
}
