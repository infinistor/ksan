package com.pspace.ifs.ksan.osd;

import static com.google.common.io.BaseEncoding.base16;

import java.io.File;
import java.io.OutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.io.BufferedReader;
import java.io.FileReader;

import com.pspace.ifs.ksan.osd.utils.OSDConfig;
import com.pspace.ifs.ksan.osd.utils.OSDConstants;
import com.pspace.ifs.ksan.osd.utils.OSDUtils;
import com.pspace.ifs.ksan.libs.KsanUtils;
import com.pspace.ifs.ksan.libs.data.OsdData;
import com.pspace.ifs.ksan.libs.multipart.Part;
import com.pspace.ifs.ksan.libs.PrintStack;
import com.pspace.ifs.ksan.osd.DoEmptyTrash;
import com.pspace.ifs.ksan.libs.DiskManager;
import com.pspace.ifs.ksan.libs.HeartbeatManager;
import com.pspace.ifs.ksan.libs.config.AgentConfig;
import com.pspace.ifs.ksan.libs.osd.OSDClient;
import com.pspace.ifs.ksan.libs.osd.OsdAuth;
import com.pspace.ifs.ksan.libs.Constants;

import com.google.common.base.Strings;
import com.google.common.primitives.Longs;
import de.sfuhrm.openssl4j.OpenSSL4JProvider;
import org.apache.commons.crypto.stream.CtrCryptoInputStream;
import org.apache.commons.crypto.stream.CtrCryptoOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class Worker implements Runnable {
    private final static Logger logger = LoggerFactory.getLogger(Worker.class);
    private Socket socket;
    private String localIP;
    
    Worker(Socket socket) {
        this.socket = socket;
        localIP = KsanUtils.getLocalIP();
    }

    @Override
    public void run() {
        try {
            boolean flag = true;

            while (true) {
                if (socket == null) {
                    logger.info("socket is null ... break");
                    break;
                }

                int length = socket.getInputStream().read();
                if (length == -1) {
                    logger.info("socket {} EOF ... socket close.", socket.getRemoteSocketAddress().toString());
                    socket.close();
                    break;
                }

                String header = readAuthenticatedHeader(length);
                if (header == null) {
                    break;
                }
                logger.debug("read header : {}", header);
                String[] headers = header.split(OsdData.DELIMITER, -1);
                String indicator = headers[0];

                if (!OsdPathGuard.isAllowed(headers)) {
                    logger.error("request is rejected. path is not allowed. socket : {}, indicator : {}, path : {}",
                        socket.getRemoteSocketAddress(), indicator, headers.length > OsdData.PATH_INDEX ? headers[OsdData.PATH_INDEX] : "");
                    break;
                }

                switch (indicator) {
                case OsdData.GET:
                    get(headers);
                    break;
                
                case OsdData.PUT:
                    put(headers);
                    break;

                case OsdData.PUT_RANGE:
                    putRange(headers);
                    break;
                
                case OsdData.DELETE:
                    delete(headers);
                    break;

                case OsdData.DELETE_REPLICA:
                    deleteReplica(headers);
                    break;

                case OsdData.COPY:
                    copy(headers);
                    break;

                case OsdData.GET_PART:
                    getPart(headers);
                    break;

                case OsdData.PART:
                    part(headers);
                    break;

                case OsdData.DELETE_PART:
                    deletePart(headers);
                    break;

                case OsdData.PART_COPY:
                    partCopy(headers);
                    break;

                case OsdData.COMPLETE_MULTIPART:
                    completeMultipart(headers);
                    break;

                case OsdData.ABORT_MULTIPART:
                    abortMultipart(headers);
                    break;

                case OsdData.STOP:
                    // isRunning = false;
                    break;

                case OsdData.GET_EC_PART:
                    getECPart(headers);
                    break;

                case OsdData.PUT_EC_PART:
                    putECPart(headers);
                    break;

                case OsdData.DELETE_EC_PART:
                    deleteECPart(headers);
                    break;

                case OsdData.GET_MULTIPART:
                    getMuiltipart(headers);
                    break;

                default:
                    logger.error(OSDConstants.LOG_OSD_SERVER_UNKNOWN_INDICATOR, indicator);
                    flag = true;
                }
                
                if (flag) {
                    break;
                }
            }
        } catch (IOException | NoSuchAlgorithmException | RuntimeException e) {
            logger.info("socket : {} - {}", socket.getRemoteSocketAddress().toString(), e.getMessage());
            PrintStack.logging(logger, e);
        } finally {
            try {
                if (socket != null) {
                    socket.close();
                }
            } catch (IOException e) {
                logger.error(e.getMessage());
            }
        }
    }

    /**
     * 접속한 상대가 키를 가졌는지 확인하고 요청 헤더를 돌려준다. 확인하지 못하면 null (OsdAuth 참고).
     * 인증 전에는 아무 응답도 하지 않고, 작업 스레드를 오래 잡지 못하게 시간을 제한한다.
     */
    private String readAuthenticatedHeader(int digits) throws IOException {
        socket.setSoTimeout(OsdAuth.TIMEOUT_MS);

        byte[] hello = OsdAuth.readFrame(socket.getInputStream(), digits, OsdAuth.HELLO_MAX_LENGTH);
        if (!OsdAuth.HELLO.equals(new String(hello, StandardCharsets.UTF_8))) {
            logger.error("request is rejected. not authenticated. socket : {}", socket.getRemoteSocketAddress());
            return null;
        }

        byte[] nonce = OsdAuth.newNonce();
        socket.getOutputStream().write(nonce);
        socket.getOutputStream().flush();

        byte[] header = OsdAuth.readFrame(socket.getInputStream(), socket.getInputStream().read(), OSDConstants.HEADERSIZE);
        byte[] mac = OsdAuth.readFully(socket.getInputStream(), OsdAuth.MAC_LENGTH);
        if (!OsdAuth.verify(nonce, header, mac)) {
            logger.error("request is rejected. authentication failed. check PortalApiKey in ksanAgent.conf. socket : {}", socket.getRemoteSocketAddress());
            return null;
        }

        socket.setSoTimeout(0);
        return new String(header, StandardCharsets.UTF_8);
    }

    private void get(String[] headers) throws IOException {
        logger.debug(OSDConstants.LOG_OSD_SERVER_GET_START);
        String path = headers[OsdData.PATH_INDEX];
        String objId = headers[OsdData.OBJID_INDEX];
        String versionId = headers[OsdData.VERSIONID_INDEX];
        String sourceRange = headers[OsdData.SOURCE_RANGE_INDEX];
        String key = headers[OsdData.KEY_INDEX];
        long readTotal = 0L;
        CtrCryptoInputStream encryptIS = null;
        
        logger.debug(OSDConstants.LOG_OSD_SERVER_GET_INFO, path, objId, versionId, sourceRange, key);

        byte[] buffer = new byte[OSDConstants.MAXBUFSIZE];
        File file = new File(KsanUtils.makeObjPath(path, objId, versionId));
        logger.debug("file : {}", file.getAbsolutePath());

        if (key.equalsIgnoreCase(OSDConstants.STR_NULL)) {
            key = null;
        }

        try {
            if (!Strings.isNullOrEmpty(key)) {
                try (FileInputStream fis = new FileInputStream(file)) {
                    long remainLength = 0L;
                    int readLength = 0;
                    int readBytes;
        
                    encryptIS = OSDUtils.initCtrDecrypt(fis, key);

                    if (Strings.isNullOrEmpty(sourceRange)) {
                        remainLength = file.length();
                        while ((readLength = encryptIS.read(buffer, 0, OSDConstants.BUFSIZE)) != -1) {
                            readTotal += readLength;
                            socket.getOutputStream().write(buffer, 0, readLength);
                        }
                    } else {
                        String[] ranges = sourceRange.split(OSDConstants.SLASH);
                        long offset = 0L;
                        long length = 0L;
                        for (String range : ranges) {
                            String[] rangeParts = range.split(OSDConstants.COMMA);
                            Long offsetLong = Longs.tryParse(rangeParts[OSDConstants.RANGE_OFFSET_INDEX]);
                            Long lengthLong = Longs.tryParse(rangeParts[OSDConstants.RANGE_LENGTH_INDEX]);
                            offset = offsetLong == null ? 0L : offsetLong;
                            length = lengthLong == null ? 0L : lengthLong;

                            logger.debug(OSDConstants.LOG_OSD_SERVER_RANGE_INFO, offset, length);
        
                            if (offset > 0) {
                                long skip = encryptIS.skip(offset);
                                if (skip != offset) {
                                    logger.error(OSDConstants.LOG_OSD_SERVER_SKIP_ERROR, offset, skip);
                                }
                            }
                            remainLength = length;
                            while (remainLength > 0) {
                                readBytes = 0;
                                if (remainLength < OSDConstants.MAXBUFSIZE) {
                                    readBytes = (int)remainLength;
                                } else {
                                    readBytes = OSDConstants.MAXBUFSIZE;
                                }
    
                                readLength = encryptIS.read(buffer, 0, readBytes);
                                
                                readTotal += readLength;
                                socket.getOutputStream().write(buffer, 0, readLength);
                                remainLength -= readLength;
                            }
                        }
                    }
                }
            } else {
                try (FileInputStream fis = new FileInputStream(file)) {
                    long remainLength = 0L;
                    int readLength = 0;
                    int readBytes;
        
                    if (Strings.isNullOrEmpty(sourceRange)) {
                        remainLength = file.length();
                        while (remainLength > 0) {
                            readBytes = 0;
                            if (remainLength < OSDConstants.MAXBUFSIZE) {
                                readBytes = (int)remainLength;
                            } else {
                                readBytes = OSDConstants.MAXBUFSIZE;
                            }
    
                            readLength = fis.read(buffer, 0, readBytes);
                            
                            readTotal += readLength;
                            socket.getOutputStream().write(buffer, 0, readLength);
                            remainLength -= readLength;
                        }
                    } else {
                        String[] ranges = sourceRange.split(OSDConstants.SLASH);
                        long offset = 0L;
                        long length = 0L;
                        for (String range : ranges) {
                            String[] rangeParts = range.split(OSDConstants.COMMA);
                            Long offsetLong = Longs.tryParse(rangeParts[OSDConstants.RANGE_OFFSET_INDEX]);
                            Long lengthLong = Longs.tryParse(rangeParts[OSDConstants.RANGE_LENGTH_INDEX]);
                            offset = offsetLong == null ? 0L : offsetLong;
                            length = lengthLong == null ? file.length() : lengthLong;
                            logger.debug(OSDConstants.LOG_OSD_SERVER_RANGE_INFO, offset, length);
        
                            if (offset > 0) {
                                long skip = fis.skip(offset);
                                if (skip != offset) {
                                    logger.error(OSDConstants.LOG_OSD_SERVER_SKIP_ERROR, offset, skip);
                                }
                            }
                            remainLength = length;
                            while (remainLength > 0) {
                                readBytes = 0;
                                if (remainLength < OSDConstants.MAXBUFSIZE) {
                                    readBytes = (int)remainLength;
                                } else {
                                    readBytes = OSDConstants.MAXBUFSIZE;
                                }
    
                                readLength = fis.read(buffer, 0, readBytes);
                                
                                readTotal += readLength;
                                socket.getOutputStream().write(buffer, 0, readLength);
                                remainLength -= readLength;
                            }
                        }
                    }
                }
            }   
        } catch (RuntimeException e) {
            PrintStack.logging(logger, e);
            socket.close();
        } catch (Exception e) {
            PrintStack.logging(logger, e);
            socket.close();
        }
        
        socket.getOutputStream().flush();
        logger.info(OSDConstants.LOG_OSD_SERVER_GET_SUCCESS_INFO, path, objId, versionId, sourceRange, readTotal);
    }

    private void getECPart(String[] headers) throws IOException {
        logger.debug(OSDConstants.LOG_OSD_SERVER_GET_EC_PART_START);
        String path = headers[OsdData.PATH_INDEX];
        logger.debug("path : {}", path);
        byte[] buffer = new byte[OSDConstants.MAXBUFSIZE];
        File file = new File(path);

        try (FileInputStream fis = new FileInputStream(file)) {
            long remainLength = file.length();
            int readLength = 0;
            int readBytes;

            while (remainLength > 0) {
                readBytes = 0;
                if (remainLength < OSDConstants.MAXBUFSIZE) {
                    readBytes = (int)remainLength;
                } else {
                    readBytes = OSDConstants.MAXBUFSIZE;
                }
                readLength = fis.read(buffer, 0, readBytes);
                socket.getOutputStream().write(buffer, 0, readLength);
                remainLength -= readLength;
            }
            socket.getOutputStream().flush();
        } catch (IOException e) {
            PrintStack.logging(logger, e);
            socket.close();
        }

        logger.debug(OSDConstants.LOG_OSD_SERVER_GET_EC_PART_END);
    }

    private void put(String[] headers) throws IOException {
        logger.debug(OSDConstants.LOG_OSD_SERVER_PUT_START);
        String path = headers[OsdData.PATH_INDEX];
        String objId = headers[OsdData.OBJID_INDEX];
        String versionId = headers[OsdData.VERSIONID_INDEX];
        Long lengthLong = Longs.tryParse(headers[OsdData.PUT_LENGTH_INDEX]);
        long length = lengthLong == null ? 0L : lengthLong;
        String replication = headers[OsdData.PUT_REPLICATION_INDEX];
        String replicaDiskID = headers[OsdData.PUT_REPLICA_DISK_ID_INDEX];
        String key = headers[OsdData.PUT_KEY_INDEX];
        String mode  = headers[OsdData.PUT_MODE_INDEX];
        CtrCryptoOutputStream encryptOS = null;

        logger.debug(OSDConstants.LOG_OSD_SERVER_PUT_INFO, path, objId, versionId, length, replication, mode);

        try {
            boolean isNoDisk = false;
            if (mode != null) {
                if (mode.equals(OSDConstants.PERFORMANCE_MODE_NO_DISK)) {
                    isNoDisk = true;
                }
            }

            byte[] buffer = new byte[OSDConstants.MAXBUFSIZE];
            File file = null;
            File tmpFile = null;
            File trashFile = null;

            if (key.equalsIgnoreCase(OSDConstants.STR_NULL)) {
                key = null;
            }
            if (!Strings.isNullOrEmpty(key)) {
                if (OSDConfig.getInstance().isCacheDiskpath()) {
                    tmpFile = new File(KsanUtils.makeTempPath(OSDConfig.getInstance().getCacheDiskpath() + path, objId, versionId));
                    file = new File(KsanUtils.makeObjPath(OSDConfig.getInstance().getCacheDiskpath() + path, objId, versionId));
                } else {
                    tmpFile = new File(KsanUtils.makeTempPath(path, objId, versionId));
                    file = new File(KsanUtils.makeObjPath(path, objId, versionId));
                }

                try (FileOutputStream fos = new FileOutputStream(tmpFile, false)) {
                // try (FileOutputStream fos = new FileOutputStream(file, false)) {
                    int readLength = 0;
                    long remainLength = length;
                    int readMax = (int) (length < OSDConstants.BUFSIZE ? length : OSDConstants.BUFSIZE);
                    encryptOS = OSDUtils.initCtrEncrypt(fos, key);
                    while ((readLength = socket.getInputStream().read(buffer, 0, readMax)) != -1) {
                        remainLength -= readLength;
                        if (!isNoDisk) {
                            encryptOS.write(buffer, 0, readLength);
                        }
                        if (remainLength <= 0) {
                            break;
                        }
                        readMax = (int) (remainLength < OSDConstants.BUFSIZE ? remainLength : OSDConstants.BUFSIZE);
                    }
                    // if (!isNoDisk) {
                    //     encryptOS.flush();
                    // }
                }
            } else {
                if (OSDConfig.getInstance().isCacheDiskpath()) {
                    tmpFile = new File(KsanUtils.makeTempPath(OSDConfig.getInstance().getCacheDiskpath() + path, objId, versionId));
                    file = new File(KsanUtils.makeObjPath(OSDConfig.getInstance().getCacheDiskpath() + path, objId, versionId));
                } else {
                    tmpFile = new File(KsanUtils.makeTempPath(path, objId, versionId));
                    file = new File(KsanUtils.makeObjPath(path, objId, versionId));
                }

                try (FileOutputStream fos = new FileOutputStream(tmpFile, false)) {
                // try (FileOutputStream fos = new FileOutputStream(file, false)) {
                    int readLength = 0;
                    long remainLength = length;
                    int readMax = (int) (length < OSDConstants.MAXBUFSIZE ? length : OSDConstants.MAXBUFSIZE);
                    while ((readLength = socket.getInputStream().read(buffer, 0, readMax)) != -1) {
                        remainLength -= readLength;
                        if (!isNoDisk) {
                            fos.write(buffer, 0, readLength);
                        }
                        if (remainLength <= 0) {
                            break;
                        }
                        readMax = (int) (remainLength < OSDConstants.MAXBUFSIZE ? remainLength : OSDConstants.MAXBUFSIZE);
                    }
                    // if (!isNoDisk) {
                    //     fos.flush();
                    // }
                }
            }

            if (file.exists()) {
                File temp = new File(file.getAbsolutePath());
                logger.info("file is already exists : {}", file.getAbsolutePath());
                if (OSDConfig.getInstance().isCacheDiskpath()) {
                    trashFile = new File(KsanUtils.makeTrashPath(OSDConfig.getInstance().getCacheDiskpath() + path, objId, versionId));
                } else {
                    trashFile = new File(KsanUtils.makeTrashPath(path, objId, versionId));
                }
                retryRenameTo(temp, trashFile);
            }

            if (tmpFile != null) {
                KsanUtils.setAttributeFileReplication(tmpFile, replication, replicaDiskID);
                retryRenameTo(tmpFile, file);
            } else {
                logger.error("tmpFile is null");
            }

            // if (file != null && file.exists()) {
            //     KsanUtils.setAttributeFileReplication(file, replication, replicaDiskID);
            // } else {
            //     logger.error("file is deleted");
            // }
            
            if (OSDConfig.getInstance().isCacheDiskpath()) {
                String linkPath = KsanUtils.makeObjPath(path, objId, versionId);
                File oldFile = new File(linkPath);
                if (oldFile.exists()) {
                    oldFile.delete();
                }
                Files.createSymbolicLink(Paths.get(linkPath), Paths.get(file.getAbsolutePath()));
            }
        } catch (IOException e) {
            PrintStack.logging(logger, e);
            // socket.close();
        } catch (Exception e) {
            PrintStack.logging(logger, e);
            // socket.close();
        } finally {
            if (encryptOS != null) {
                encryptOS.close();
            }
        }

        logger.info(OSDConstants.LOG_OSD_SERVER_PUT_SUCCESS_INFO, path, objId, versionId, length);
    }

    private void putECPart(String[] headers) throws IOException {
        logger.debug(OSDConstants.LOG_OSD_SERVER_PUT_EC_PART_START);
        String path = headers[OsdData.PATH_INDEX];
        Long lengthLong = Longs.tryParse(headers[OsdData.PUT_EC_LENGTH_INDEX]);
        long length = lengthLong == null ? 0L : lengthLong;

        byte[] buffer = new byte[OSDConstants.MAXBUFSIZE];
        File file = new File(path);
        com.google.common.io.Files.createParentDirs(file);
        try (FileOutputStream fos = new FileOutputStream(file, false)) {
            int readLength = 0;
            long remainLength = length;
            int readMax = (int) (length < OSDConstants.MAXBUFSIZE ? length : OSDConstants.MAXBUFSIZE);
            while ((readLength = socket.getInputStream().read(buffer, 0, readMax)) != -1) {
                remainLength -= readLength;
                fos.write(buffer, 0, readLength);
                if (remainLength <= 0) {
                    break;
                }
                readMax = (int) (remainLength < OSDConstants.MAXBUFSIZE ? remainLength : OSDConstants.MAXBUFSIZE);
            }
        }
        logger.debug(OSDConstants.LOG_OSD_SERVER_PUT_EC_PART_END);
    }

    private void delete(String[] headers) throws IOException {
        logger.debug(OSDConstants.LOG_OSD_SERVER_DELETE_START);
        String path = headers[OsdData.PATH_INDEX];
        String objId = headers[OsdData.OBJID_INDEX];
        String versionId = headers[OsdData.VERSIONID_INDEX];
        logger.debug(OSDConstants.LOG_OSD_SERVER_DELETE_INFO, path, objId, versionId);
        boolean isCache = false;
        File file = null;
        File trashFile = null;
        if (OSDConfig.getInstance().isCacheDiskpath()) {
            file = new File(KsanUtils.makeObjPath(OSDConfig.getInstance().getCacheDiskpath() + path, objId, versionId));
            if (file.exists()) {
                isCache = true;
                trashFile = new File(KsanUtils.makeTrashPath(OSDConfig.getInstance().getCacheDiskpath() + path, objId, versionId));
            } else {
                file = new File(KsanUtils.makeObjPath(path, objId, versionId));
                trashFile = new File(KsanUtils.makeTrashPath(path, objId, versionId));
            }
        } else {
            file = new File(KsanUtils.makeObjPath(path, objId, versionId));
            trashFile = new File(KsanUtils.makeTrashPath(path, objId, versionId));
        }
        
        retryRenameTo(file, trashFile);
        if (isCache) {
            File link = new File(KsanUtils.makeObjPath(path, objId, versionId));
            if (!link.delete()) {
                logger.error(OSDConstants.LOG_OSD_DELETE_LINK_FILE_FAILED, link.getAbsolutePath());
            }
        }

        logger.info(OSDConstants.LOG_OSD_SERVER_DELETE_SUCCESS_INFO, path, objId, versionId);
    }

    private void deletePart(String[] headers) throws IOException {
        logger.debug(OSDConstants.LOG_OSD_SERVER_DELETE_PART_START);
        String path = headers[OsdData.PATH_INDEX];
        String objId = headers[OsdData.OBJID_INDEX];
        String uploadId = headers[OsdData.PART_DELETE_UPLOADID_INDEX];
        String partNumber = headers[OsdData.PART_DELETE_PARTNUMBER_INDEX];
        logger.debug(OSDConstants.LOG_OSD_SERVER_DELETE_PART_INFO, path, objId, uploadId, partNumber);

        File file = new File(KsanUtils.makePartPath(path, objId, uploadId, partNumber));
        File trashFile = new File(KsanUtils.makeTrashPath(path, objId, uploadId));
        if (file.exists()) {
            retryRenameTo(file, trashFile);
        } else {
            logger.error("does not exist: {}", file.getAbsolutePath());
        }

        logger.info(OSDConstants.LOG_OSD_SERVER_DELETE_PART_SUCCESS_INFO, path, objId, uploadId, partNumber);
    }

    private void deleteECPart(String[] headers) {
        logger.debug(OSDConstants.LOG_OSD_SERVER_DELETE_EC_PART_START);
        String path = headers[OsdData.PATH_INDEX];
        
        File file = new File(path);
        if (file.exists()) {
            if (!file.delete()) {
                logger.error(OSDConstants.LOG_OSD_EC_PART_DELETE_FAILED, path);
            } else {
                logger.debug(OSDConstants.LOG_OSD_EC_PART_DELETE, path);
            }
        } else {
            logger.debug(OSDConstants.LOG_EC_PART_DOES_NOT_EXIST, path);
        }
        logger.debug(OSDConstants.LOG_OSD_SERVER_DELETE_EC_PART_END);
    }

    private void deleteReplica(String[] headers) throws IOException {
        logger.debug(OSDConstants.LOG_OSD_SERVER_DELETE_REPLICA_START);
        String path = headers[OsdData.PATH_INDEX];
        logger.debug(OSDConstants.LOG_OSD_SERVER_DELETE_REPLICA_PATH, path);

        File file = new File(path);
        if (file.exists()) {
            if (!file.delete()) {
                logger.error(OSDConstants.LOG_OSD_REPLICA_DELETE_FAILED, path);
            } else {
                logger.debug(OSDConstants.LOG_OSD_REPLICA_DELETE, path);
            }
        } else {
            logger.info(OSDConstants.LOG_OSD_REPLICA_DOES_NOT_EXIST, path);
        }
        
        logger.debug(OSDConstants.LOG_OSD_SERVER_DELETE_REPLICA_END);
    }

    private void copy(String[] headers) throws IOException, NoSuchAlgorithmException {
        logger.debug(OSDConstants.LOG_OSD_SERVER_COPY_START);
        String srcPath = headers[OsdData.PATH_INDEX];
        String srcObjId = headers[OsdData.OBJID_INDEX];
        String srcVersionId = headers[OsdData.VERSIONID_INDEX];
        String destPath = headers[OsdData.DEST_PATH_INDEX];
        String destObjId = headers[OsdData.DEST_OBJID_INDEX];
        String destVersionId = headers[OsdData.DEST_VERSIONID_INDEX];
        String replication = headers[OsdData.COPY_REPLICATION_INDED];
        String replicaDiskID = headers[OsdData.COPY_REPLICA_DISK_ID_INDEX];

        logger.debug(OSDConstants.LOG_OSD_SERVER_COPY_INFO, srcPath, srcObjId, srcVersionId, destPath, destObjId, destVersionId);

        String destIP = DiskManager.getInstance().getOSDIP(replicaDiskID);
        if (destIP == null) {
            logger.error(OSDConstants.LOG_OSD_SERVER_CAN_NOT_FIND_OSD_IP, destPath);
            return;
        }

        byte[] buffer = new byte[OSDConstants.MAXBUFSIZE];
        File srcFile = new File(KsanUtils.makeObjPath(srcPath, srcObjId, srcVersionId));
        try (FileInputStream fis = new FileInputStream(srcFile)) {
            if (localIP.equals(destIP)) {
                if (!OsdPathGuard.isAllowedDisk(destPath)) {
                    logger.error("copy is rejected. destination path is not allowed : {}", destPath);
                    return;
                }
                File file = new File(KsanUtils.makeObjPath(destPath, destObjId, destVersionId));
                File tmpFile = new File(KsanUtils.makeTempPath(destPath, destObjId, destVersionId));
                File trashFile = new File(KsanUtils.makeTrashPath(destPath, destObjId, destVersionId));
    
                com.google.common.io.Files.createParentDirs(file);
                com.google.common.io.Files.createParentDirs(tmpFile);
                try (FileOutputStream fos = new FileOutputStream(tmpFile, false)) {
                    int readLength = 0;
                    while ((readLength = fis.read(buffer, 0, OSDConstants.MAXBUFSIZE)) != -1) {
                        fos.write(buffer, 0, readLength);
                    }
                    fos.flush();
                }
                if (file.exists()) {
                    File temp = new File(file.getAbsolutePath());
                    retryRenameTo(temp, trashFile);
                }
                KsanUtils.setAttributeFileReplication(file, replication, replicaDiskID);
                retryRenameTo(tmpFile, file);
            } else {
                try (Socket destSocket = new Socket(destIP, OSDConfig.getInstance().getPort())) {
                    String header = OsdData.PUT 
                                    + OsdData.DELIMITER + destPath 
                                    + OsdData.DELIMITER + destObjId 
                                    + OsdData.DELIMITER + destVersionId 
                                    + OsdData.DELIMITER + String.valueOf(srcFile.length())
                                    + OsdData.DELIMITER + replication
                                    + OsdData.DELIMITER + replicaDiskID;
                    logger.debug(OSDConstants.LOG_OSD_SERVER_COPY_RELAY_OSD, destIP, header);
                    sendHeader(destSocket, header);
                    MessageDigest md5er = MessageDigest.getInstance(OSDConstants.MD5, new OpenSSL4JProvider());

                    int readLength = 0;
                    while ((readLength = fis.read(buffer, 0, OSDConstants.MAXBUFSIZE)) != -1) {
                        destSocket.getOutputStream().write(buffer, 0, readLength);
                        md5er.update(buffer, 0, readLength);
                    }
                    destSocket.getOutputStream().flush();

                    byte[] digest = md5er.digest();
                    String eTag = base16().lowerCase().encode(digest);

                    OsdData data = receiveData(destSocket);
                    if (!eTag.equals(data.getETag())) {
                        logger.error(OSDConstants.LOG_OSD_SERVER_DIFFERENCE_ETAG, eTag, data.getETag());
                    }
                }
            }
        }

        logger.info(OSDConstants.LOG_OSD_SERVER_COPY_SUCCESS_INFO, srcPath, srcObjId, srcVersionId, destPath, destObjId, destVersionId);
    }

    private void getPart(String[] headers) throws IOException {
        logger.debug(OSDConstants.LOG_OSD_SERVER_GET_PART_START);
        String path = headers[OsdData.PATH_INDEX];
        String range = headers[OsdData.PART_RANGE_INDEX];

        long readTotal = 0L;
        logger.debug(OSDConstants.LOG_OSD_SERVER_GET_PART_INFO, path, range);

        byte[] buffer = new byte[OSDConstants.MAXBUFSIZE];
        File file = null;
        if (OSDConfig.getInstance().isCacheDiskpath()) {
            file = new File(OSDConfig.getInstance().getCacheDiskpath() + path);
        } else {
            file = new File(path);
        }
        try (FileInputStream fis = new FileInputStream(file)) {
            long remainLength = 0L;
            int readLength = 0;
            int readBytes;
            long offset = 0L;
            long last = 0L;

            if (!Strings.isNullOrEmpty(range)) {
                String[] rangeInfo = range.split(OSDConstants.DASH);
                offset = Long.parseLong(rangeInfo[0]);
                last = Long.parseLong(rangeInfo[1]);
                remainLength = last - offset + 1;
                long skip = fis.skip(offset);
                if (skip != offset) {
                    logger.error(OSDConstants.LOG_OSD_SERVER_SKIP_ERROR, offset, skip);
                }
            } else {
                remainLength = file.length();
            }
            
            logger.debug("file length : {}", remainLength);
            
            while (remainLength > 0) {
                readBytes = 0;
                if (remainLength < OSDConstants.MAXBUFSIZE) {
                    readBytes = (int)remainLength;
                } else {
                    readBytes = OSDConstants.MAXBUFSIZE;
                }
                readLength = fis.read(buffer, 0, readBytes);
                readTotal += readLength;
                socket.getOutputStream().write(buffer, 0, readLength);
                remainLength -= readLength;
            }
        }
        logger.debug(OSDConstants.LOG_OSD_SERVER_GET_PART_END, readTotal);
        logger.info(OSDConstants.LOG_OSD_SERVER_GET_PART_SUCCESS_INFO, path, range);
        socket.getOutputStream().flush();
    }

    private void part(String[] headers) throws IOException {
        logger.debug(OSDConstants.LOG_OSD_SERVER_PART_START);
        String path = headers[OsdData.PATH_INDEX];
        String objId = headers[OsdData.OBJID_INDEX];
        String uploadId = headers[OsdData.UPLOAD_KEY_INDEX];
        String partNo = headers[OsdData.PART_NO_INDEX];
        Long lengthLong = Longs.tryParse(headers[OsdData.PART_LENGTH_INDEX]);
        long length = lengthLong == null ? 0L : lengthLong;
        String key = headers[OsdData.PART_KEY_INDEX];
        CtrCryptoOutputStream encryptOS = null;

        logger.debug(OSDConstants.LOG_OSD_SERVER_PART_INFO, path, objId, uploadId, partNo, length, key);

        byte[] buffer = new byte[OSDConstants.MAXBUFSIZE];
        File tmpFile = null;
        if (OSDConfig.getInstance().isCacheDiskpath()) {
            tmpFile = new File(KsanUtils.makePartPath(OSDConfig.getInstance().getCacheDiskpath() + path, objId, uploadId, partNo));
        } else {
            tmpFile = new File(KsanUtils.makePartPath(path, objId, uploadId, partNo));
        }

        if (key.equalsIgnoreCase(OSDConstants.STR_NULL)) {
            key = null;
        }
        if (!Strings.isNullOrEmpty(key)) {
            try (FileOutputStream fos = new FileOutputStream(tmpFile, false)) {
                int readLength = 0;
                long remainLength = length;
                int readMax = (int) (length < OSDConstants.MAXBUFSIZE ? length : OSDConstants.MAXBUFSIZE);
                encryptOS = OSDUtils.initCtrEncrypt(fos, key);
                while ((readLength = socket.getInputStream().read(buffer, 0, readMax)) != -1) {
                    remainLength -= readLength;
                    encryptOS.write(buffer, 0, readLength);
                    if (remainLength <= 0) {
                        break;
                    }
                    readMax = (int) (remainLength < OSDConstants.MAXBUFSIZE ? remainLength : OSDConstants.MAXBUFSIZE);
                }
                encryptOS.flush();
            }
        } else {
            try (FileOutputStream fos = new FileOutputStream(tmpFile, false)) {
                int readLength = 0;
                long remainLength = length;
                int readMax = (int) (length < OSDConstants.MAXBUFSIZE ? length : OSDConstants.MAXBUFSIZE);
                while ((readLength = socket.getInputStream().read(buffer, 0, readMax)) != -1) {
                    remainLength -= readLength;
                    fos.write(buffer, 0, readLength);
                    if (remainLength <= 0) {
                        break;
                    }
                    readMax = (int) (remainLength < OSDConstants.MAXBUFSIZE ? remainLength : OSDConstants.MAXBUFSIZE);
                }
                fos.flush();
            }
        }

        logger.debug(OSDConstants.LOG_OSD_SERVER_PART_END);
        logger.info(OSDConstants.LOG_OSD_SERVER_PART_SUCCESS_INFO, path, objId, partNo, length);
    }

    private void partCopy(String[] headers) throws IOException, NoSuchAlgorithmException {
/*            
        logger.debug(OSDConstants.LOG_OSD_SERVER_PART_COPY_START);
        String srcDiskId = headers[OsdData.PATH_INDEX];
        String srcObjId = headers[OsdData.OBJID_INDEX];
        String srcVersionId = headers[OsdData.VERSIONID_INDEX];
        String destPath = headers[OsdData.DEST_PATH_INDEX];
        String destObjId = headers[OsdData.DEST_OBJID_INDEX];
        String destPartNo = headers[OsdData.DEST_PARTNO_INDEX];
        String copySourceRange = headers[OsdData.SRC_RANAGE_INDEX];
        String srcLength = headers[OsdData.SRC_LENGTH_INDEX];

        logger.debug(OSDConstants.LOG_OSD_SERVER_PART_COPY_INFO, srcDiskId, srcObjId, srcVersionId, destPath, destObjId, destPartNo, copySourceRange);

        // String destIP = null; //findOSD(destPath);
        // if (destIP == null) {
        //     logger.error(OSDConstants.LOG_OSD_SERVER_CAN_NOT_FIND_OSD_IP, destPath);
        //     return;
        // }

        MessageDigest md5er = MessageDigest.getInstance(OSDConstants.MD5, new OpenSSL4JProvider());
        byte[] buffer = new byte[OSDConstants.MAXBUFSIZE];
        File srcFile = null; //new File(KsanUtils.makeObjPath(srcPath, srcObjId, srcVersionId));
        long remainLength = 0L;
        int readLength = 0;
        int readBytes = 0;
        long readTotal = 0L;
        String eTag = "";

        OsdData data = null;

        File tmpFile = null;
        if (OSDConfig.getInstance().isCacheDiskpath()) {
            tmpFile = new File(OSDConfig.getInstance().getCacheDiskpath() + KsanUtils.makePartPath(destPath, destObjId, destPartNo));
        } else {
            tmpFile = new File(KsanUtils.makePartPath(destPath, destObjId, destPartNo));
        }

        try (FileOutputStream fos = new FileOutputStream(tmpFile, false)) {
            String srcPath = DiskManager.getInstance().getLocalPath(srcDiskId);
            if (srcPath != null) {
                srcFile = new File(KsanUtils.makeObjPath(srcPath, srcObjId, srcVersionId));
                try (FileInputStream fis = new FileInputStream(srcFile)) {            
                    if (Strings.isNullOrEmpty(copySourceRange)) {
                        remainLength = srcFile.length();
                        while (remainLength > 0) {
                            readBytes = 0;
                            if (remainLength < OSDConstants.MAXBUFSIZE) {
                                readBytes = (int)remainLength;
                            } else {
                                readBytes = OSDConstants.MAXBUFSIZE;
                            }
    
                            readLength = fis.read(buffer, 0, readBytes);
                            readTotal += readLength;
                            fos.write(buffer, 0, readLength);
                            md5er.update(buffer, 0, readLength);
                            remainLength -= readLength;
                        }
                    } else {
                        String[] ranges = copySourceRange.split(OSDConstants.SLASH);
                        for (String range : ranges) {
                            String[] rangeParts = range.split(OSDConstants.COMMA);
                            long offset = Longs.tryParse(rangeParts[OSDConstants.RANGE_OFFSET_INDEX]);
                            long length = Longs.tryParse(rangeParts[OSDConstants.RANGE_LENGTH_INDEX]);
                            logger.debug(OSDConstants.LOG_OSD_SERVER_RANGE_INFO, offset, length);
        
                            if (offset > 0) {
                                fis.skip(offset);
                            }
                            remainLength = length;
                            while (remainLength > 0) {
                                readBytes = 0;
                                if (remainLength < OSDConstants.MAXBUFSIZE) {
                                    readBytes = (int)remainLength;
                                } else {
                                    readBytes = OSDConstants.MAXBUFSIZE;
                                }
    
                                readLength = fis.read(buffer, 0, readBytes);
                                readTotal += readLength;
                                fos.write(buffer, 0, readLength);
                                md5er.update(buffer, 0, readLength);
                                remainLength -= readLength;
                            }
                        }
                    }
                }
            } else {
                OSDClient client = new OSDClient(DiskManager.getInstance().getOSDIP(srcDiskId), OSDConfig.getInstance().getPort());
                client.getInitWithMD5(DiskManager.getInstance().getPath(srcDiskId), 
                                     srcObjId, 
                                     srcVersionId, 
                                     Long.parseLong(srcLength), 
                                     copySourceRange, 
                                     fos,
                                     md5er,
                                     "");
                readTotal = client.getWithMD5();
            }
        }

        byte[] digest = md5er.digest();
        eTag = base16().lowerCase().encode(digest);

        // try (FileInputStream fis = new FileInputStream(srcFile)) {
        //     File tmpFile = null;
        //     if (OSDConfig.getInstance().isCacheDiskpath()) {
        //         tmpFile = new File(KsanUtils.makeCachePath(KsanUtils.makeTempPath(destPath, destObjId, destPartNo)));
        //     } else {
        //         tmpFile = new File(KsanUtils.makeTempPath(destPath, destObjId, destPartNo));
        //     }
        //     com.google.common.io.Files.createParentDirs(tmpFile);
        //     try (FileOutputStream fos = new FileOutputStream(tmpFile, false)) {
        //         data = new OsdData();
        //         if (Strings.isNullOrEmpty(copySourceRange)) {
        //             remainLength = srcFile.length();
        //             data.setFileSize(remainLength);
        //             while (remainLength > 0) {
        //                 readBytes = 0;
        //                 if (remainLength < OSDConstants.MAXBUFSIZE) {
        //                     readBytes = (int)remainLength;
        //                 } else {
        //                     readBytes = OSDConstants.MAXBUFSIZE;
        //                 }
        //                 readLength = fis.read(buffer, 0, readBytes);
        //                 fos.write(buffer, 0, readLength);
        //                 md5er.update(buffer, 0, readLength);
        //                 remainLength -= readLength;
        //             }
        //             fos.flush();
        //         } else {
        //             String[] ranges = copySourceRange.split(OSDConstants.SLASH);
        //             long totalLength = 0L;
        //             for (String range : ranges) {
        //                 String[] rangeParts = range.split(OSDConstants.COMMA);
        //                 long offset = Longs.tryParse(rangeParts[OSDConstants.RANGE_OFFSET_INDEX]);
        //                 long length = Longs.tryParse(rangeParts[OSDConstants.RANGE_LENGTH_INDEX]);
        //                 logger.debug(OSDConstants.LOG_OSD_SERVER_RANGE_INFO, offset, length);

        //                 if (offset > 0) {
        //                     fis.skip(offset);
        //                 }
        //                 remainLength = length;
        //                 totalLength += length;
        //                 while (remainLength > 0) {
        //                     readBytes = 0;
        //                     if (remainLength < OSDConstants.MAXBUFSIZE) {
        //                         readBytes = (int)remainLength;
        //                     } else {
        //                         readBytes = OSDConstants.MAXBUFSIZE;
        //                     }
        //                     readLength = fis.read(buffer, 0, readBytes);
        //                     fos.write(buffer, 0, readLength);
        //                     md5er.update(buffer, 0, readLength);
        //                     remainLength -= readLength;
        //                 }
        //                 fos.flush();

        //                 data.setFileSize(totalLength);
        //             }
        //         }
        //     }
        //     byte[] digest = md5er.digest();
        //     eTag = base16().lowerCase().encode(digest);
        // }
        logger.debug("etag : {}, readTotal : {}", eTag, readTotal);
        sendData(eTag, readTotal);
        logger.debug(OSDConstants.LOG_OSD_SERVER_PART_COPY_END);
        // logger.info(OSDConstants.LOG_OSD_SERVER_PART_COPY_SUCCESS_INFO, srcPath, srcObjId, srcVersionId, destPath, destObjId, destPartNo, copySourceRange);
*/        }

    private void getMuiltipart(String[] headers) throws IOException {
        try {
        logger.debug(OSDConstants.LOG_OSD_SERVER_GET_MULTIPART_START);
        String path = headers[OsdData.PATH_INDEX];
        String objId = headers[OsdData.OBJID_INDEX];
        String versionId = headers[OsdData.VERSIONID_INDEX];
        String sourceRange = headers[OsdData.SOURCE_RANGE_INDEX];
        String key = headers[OsdData.KEY_INDEX];
        logger.debug("path : {}, objId : {}, versionId : {}, sourceRange : {}, key : {}", path, objId, versionId, sourceRange, key);
        long readTotal = 0L;
        CtrCryptoInputStream encryptIS = null;
        
        long actualSize = 0L;

        byte[] buffer = new byte[OSDConstants.MAXBUFSIZE];
        File file = new File(KsanUtils.makeObjPathForOpen(path, objId, versionId));
        boolean isBorrowOsd = false;
        if (file.exists()) {
            boolean isLink = false;
            String multipartUploadMethod = AgentConfig.getInstance().getMultipartUploadMethod();
            if (!Strings.isNullOrEmpty(multipartUploadMethod) && multipartUploadMethod.equals(Constants.MULTIPART_UPLOAD_LINK)) {
                isLink = true;
            }

            if (!isLink) {
                try (FileInputStream fis = new FileInputStream(file);
                    OutputStream os = socket.getOutputStream();) {
                    int readLength = 0;
                    long remaingLength = 0L;
                    int readBytes = 0;
                    if (Strings.isNullOrEmpty(sourceRange)) {
                        if (!Strings.isNullOrEmpty(key)) {
                            encryptIS = KsanUtils.initCtrDecrypt(fis, key);
                            while ((readLength = encryptIS.read(buffer, 0, OSDConstants.BUFSIZE)) != -1) {
                                actualSize += readLength;
                                os.write(buffer, 0, readLength);
                            }
                        } else {
                            remaingLength = file.length();
                            while (remaingLength > 0) {
                                readBytes = 0;
                                if (remaingLength < OSDConstants.MAXBUFSIZE) {
                                    readBytes = (int)remaingLength;
                                } else {
                                    readBytes = OSDConstants.MAXBUFSIZE;
                                }
                                if ((readLength = fis.read(buffer, 0, readBytes)) != -1) {
                                    actualSize += readLength;
                                    os.write(buffer, 0, readLength);
                                    remaingLength -= readLength;
                                } else {
                                    break;
                                }
                            }

                        }
                    } else {
                        String[] ranges = sourceRange.split(OSDConstants.SLASH);
                        long offset = 0L;
                        long length = 0L;
                        for (String range : ranges) {
                            String[] rangeParts = range.split(OSDConstants.COMMA);
                            Long offsetLong = Longs.tryParse(rangeParts[0]);
                            Long lengthLong = Longs.tryParse(rangeParts[1]);
                            offset = (offsetLong == null) ? 0L : offsetLong;
                            length = (lengthLong == null) ? 0L : lengthLong;
                            // logger.debug(GWConstants.LOG_S3OBJECT_OPERATION_RANGE, offset, length);

                            remaingLength = length;
                            
                            // if (!Strings.isNullOrEmpty(key)) {
                            //     encryptIS = GWUtils.initCtrDecrypt(fis, key);
                            //     if (offset > 0) {
                            //         long skip = encryptIS.skip(offset);
                            //         logger.debug("offset : {}, skip : {}", offset, skip);
                            //     }
                            //     while (remaingLength > 0) {
                            //         readBytes = 0;
                            //         if (remaingLength < GWConstants.MAXBUFSIZE) {
                            //             readBytes = (int)remaingLength;
                            //         } else {
                            //             readBytes = GWConstants.MAXBUFSIZE;
                            //         }
                            //         if ((readLength = encryptIS.read(buffer, 0, readBytes)) != -1) {
                            //             actualSize += readLength;
                            //             os.write(buffer, 0, readLength);
                            //             remaingLength -= readLength;
                            //         } else {
                            //             break;
                            //         }
                            //     }
                            // } else {
                                if (offset > 0) {
                                    long skip = fis.skip(offset);
                                    logger.debug("offset : {}, skip : {}", offset, skip);
                                }
                                while (remaingLength > 0) {
                                    readBytes = 0;
                                    if (remaingLength < OSDConstants.MAXBUFSIZE) {
                                        readBytes = (int)remaingLength;
                                    } else {
                                        readBytes = OSDConstants.MAXBUFSIZE;
                                    }
                                    if ((readLength = fis.read(buffer, 0, readBytes)) != -1) {
                                        actualSize += readLength;
                                        os.write(buffer, 0, readLength);
                                        remaingLength -= readLength;
                                    } else {
                                        break;
                                    }
                                }
                            // }
                        }
                    }
                    os.flush();
                } catch (IOException e) {
                    PrintStack.logging(logger, e);
                    // throw new GWException(GWErrorCode.SERVER_ERROR, param);
                }
            } else {
                OutputStream os = socket.getOutputStream();
                try (BufferedReader br = new BufferedReader(new FileReader(file, StandardCharsets.UTF_8))) {
                    String line = null;
                    String objDiskId = null;
                    String objPath = null;
                    long objSize = 0L;
                    long objOffset = 0L;
                    long objLast = 0L;
                    long objLength = 0L;
                    long remaingLength = 0L;
                    int readBytes = 0;
                    int readLength = 0;
                    boolean isRange = false;

                    // check range
                    if (!Strings.isNullOrEmpty(sourceRange)) {
                        br.mark(0);
                        String[] ranges = sourceRange.split(OSDConstants.SLASH);
                        long offset = 0L;
                        long length = 0L;
                        for (String range : ranges) {
                            long accOffset = 0L;
                            String[] rangeParts = range.split(OSDConstants.COMMA);
                            Long offsetLong = Longs.tryParse(rangeParts[0]);
                            Long lengthLong = Longs.tryParse(rangeParts[1]);
                            offset = offsetLong == null ? 0L : offsetLong;
                            length = lengthLong == null ? 0L : lengthLong;
                            br.reset();
                            while ((line = br.readLine()) != null) {
                                String[] infos = line.split(OSDConstants.COLON);
                                objDiskId = infos[0];
                                objPath = infos[1];
                                objSize = Long.parseLong(infos[2]);
                                long saveRemaingLength = 0L;
                                objOffset = 0L;
                                objLast = 0L;

                                if (infos.length > 3) {
                                    String[] objRanges = infos[3].split(OSDConstants.DASH);
                                    objOffset = Long.parseLong(objRanges[0]);
                                    objLast = Long.parseLong(objRanges[1]);
                                    objLength = objLast - objOffset + 1;
                                    isRange = true;
                                } else {
                                    objLength = objSize;
                                    isRange = false;
                                }

                                if (accOffset < offset) {
                                    if (accOffset + objLength <= offset) {
                                        accOffset += objLength;
                                        continue;
                                    } else {
                                        objOffset += offset - accOffset;
                                        objLength -= offset - accOffset;
                                        accOffset += objLength;
                                        isRange = true;
                                    }
                                }

                                if (objLength > length) {
                                    remaingLength = length;
                                } else {
                                    remaingLength = objLength;
                                }
                                saveRemaingLength = remaingLength;
                                
                                // check local path
                                if (DiskManager.getInstance().getLocalPath(objDiskId) != null) {
                                    // get local
                                    if (!OsdPathGuard.isAllowedFile(objPath)) {
                                        throw new IOException("part path is not allowed : " + objPath);
                                    }
                                    File partFile = new File(objPath);
                                    try (FileInputStream fis = new FileInputStream(partFile)) {
                                        if (isRange) {
                                            long skip = fis.skip(objOffset);
                                            if (skip != offset) {
                                                logger.error(OSDConstants.LOG_OSD_SERVER_SKIP_ERROR, objOffset, skip);
                                            }
                                        }
                                        while (remaingLength > 0) {
                                            readBytes = 0;
                                            if (remaingLength < OSDConstants.MAXBUFSIZE) {
                                                readBytes = (int)remaingLength;
                                            } else {
                                                readBytes = OSDConstants.MAXBUFSIZE;
                                            }
                                            readLength = fis.read(buffer, 0, readBytes);
                                            
                                            actualSize += readLength;
                                            os.write(buffer, 0, readLength);
                                            remaingLength -= readLength;
                                        }
                                        os.flush();
                                    } catch (Exception e1) {
                                        PrintStack.logging(logger, e1);
                                    }
                                } else {
                                    // get osd
                                    // OSDClient client = null; //OSDClientManager.getInstance().getOSDClient(DiskManager.getInstance().getOSDIP(objDiskId));
                                    OSDClient client = new OSDClient(DiskManager.getInstance().getOSDIP(objDiskId), OSDConfig.getInstance().getPort());
                                    isBorrowOsd = false;
                                    // if (client == null) {
                                    //     client = new OSDClient(DiskManager.getInstance().getOSDIP(objDiskId), OSDConfig.getInstance().getPort());
                                    //     isBorrowOsd = false;
                                    // } else {
                                    //     isBorrowOsd = true;
                                    // }
                                    String partRange = null;
                                    if (isRange) {
                                        partRange = objOffset + OSDConstants.DASH + (objOffset + objLength - 1);
                                    } else {
                                        partRange = OSDConstants.EMPTY_STRING;
                                    }
                                    if (remaingLength < objLength) {
                                        partRange = objOffset + OSDConstants.DASH + (objOffset + remaingLength - 1);
                                    }
                                    client.getPartInit(objPath, remaingLength, partRange, os);
                                    client.getPart();
                                    // if (isBorrowOsd) {
                                    //     OSDClientManager.getInstance().releaseOSDClient(client);
                                    // }
                                    client.close();
                                }
                                length -= saveRemaingLength;
                                if (length <= 0) {
                                    break;
                                }
                            }
                        }
                    } else {
                        while ((line = br.readLine()) != null) {
                            String[] infos = line.split(OSDConstants.COLON);
                            objDiskId = infos[0];
                            objPath = infos[1];
                            objSize = Long.parseLong(infos[2]);
                            if (infos.length > 3) {
                                String[] objRanges = infos[3].split(OSDConstants.DASH);
                                objOffset = Long.parseLong(objRanges[0]);
                                objLast = Long.parseLong(objRanges[1]);
                                objLength = objLast - objOffset + 1;
                                isRange = true;
                            } else {
                                objLength = objSize;
                                isRange = false;
                            }
                            remaingLength = objLength;
                            // check local path
                            if (DiskManager.getInstance().getLocalPath(objDiskId) != null) {
                                // get local
                                if (!OsdPathGuard.isAllowedFile(objPath)) {
                                    throw new IOException("part path is not allowed : " + objPath);
                                }
                                File partFile = new File(objPath);
                                try (FileInputStream fis = new FileInputStream(partFile)) {
                                    if (isRange) {
                                        long skip = fis.skip(objOffset);
                                        if (skip != objOffset) {
                                            logger.error(OSDConstants.LOG_OSD_SERVER_SKIP_ERROR, objOffset, skip);
                                        }
                                    }
                                    while (remaingLength > 0) {
                                        readBytes = 0;
                                        if (remaingLength < OSDConstants.MAXBUFSIZE) {
                                            readBytes = (int)remaingLength;
                                        } else {
                                            readBytes = OSDConstants.MAXBUFSIZE;
                                        }
                                        readLength = fis.read(buffer, 0, readBytes);
                                        
                                        actualSize += readLength;
                                        os.write(buffer, 0, readLength);
                                        remaingLength -= readLength;
                                    }
                                    os.flush();
                                } catch (Exception e1) {
                                    PrintStack.logging(logger, e1);
                                }
                            } else {
                                // get osd
                                // OSDClient client = null; //OSDClientManager.getInstance().getOSDClient(DiskManager.getInstance().getOSDIP(objDiskId));
                                OSDClient client = new OSDClient(DiskManager.getInstance().getOSDIP(objDiskId), OSDConfig.getInstance().getPort());
                                isBorrowOsd = false;
                                // if (client == null) {
                                //     client = new OSDClient(DiskManager.getInstance().getOSDIP(objDiskId), OSDConfig.getInstance().getPort());
                                //     isBorrowOsd = false;
                                // } else {
                                //     isBorrowOsd = true;
                                // }
                                String partRange = null;
                                if (isRange) {
                                    partRange = infos[3];
                                } else {
                                    partRange = OSDConstants.EMPTY_STRING;
                                }
                                client.getPartInit(objPath, objSize, partRange, os);
                                client.getPart();
                                client.close();
                                // if (isBorrowOsd) {
                                //     OSDClientManager.getInstance().releaseOSDClient(client);
                                // }
                            }
                        }
                    }
                } catch (RuntimeException e) {
                    PrintStack.logging(logger, e);
                } catch (Exception e) {
                    PrintStack.logging(logger, e);
                }
            }
        } else {
            logger.error("not found multipart file : " + file.getAbsolutePath());
        }
    } catch (RuntimeException e) {
        PrintStack.logging(logger, e);
    } catch (Exception e) {
        PrintStack.logging(logger, e);
    }
        // logger.debug(OSDConstants.LOG_OSD_SERVER_GET_INFO, path, objId, versionId, sourceRange);

        // byte[] buffer = new byte[OSDConstants.MAXBUFSIZE];
        // File file = new File(KsanUtils.makeObjPath(path, objId, versionId));

        // if (file.exists()) {
        //     try (BufferedReader br = new BufferedReader(new FileReader(file))) {
        //         String line = null;
        //         String objDiskId = null;
        //         String objPath = null;
        //         long objSize = 0L;
        //         long objOffset = 0L;
        //         long objLast = 0L;
        //         long objLength = 0L;
        //         long remaingLength = 0L;
        //         int readBytes = 0;
        //         int readLength = 0;
        //         boolean isRange = false;

        //         // check range
        //         if (!Strings.isNullOrEmpty(sourceRange)) {
        //             long accOffset = 0L;
        //             br.mark(0);
        //             String[] ranges = sourceRange.split(OSDConstants.SLASH);
        //             for (String range : ranges) {
        //                 String[] rangeParts = range.split(OSDConstants.COMMA);
        //                 long offset = Longs.tryParse(rangeParts[0]);
        //                 long length = Longs.tryParse(rangeParts[1]);

        //                 long newOffset = 0L;
        //                 long newLength = 0L;
        //                 br.reset();
        //                 while ((line = br.readLine()) != null) {
        //                     String[] infos = line.split(OSDConstants.COLON);
        //                     objDiskId = infos[0];
        //                     objPath = infos[1];
        //                     objSize = Long.parseLong(infos[2]);
        //                     if (infos.length > 3) {
        //                         String[] objRanges = infos[3].split(OSDConstants.DASH);
        //                         objOffset = Long.parseLong(objRanges[0]);
        //                         objLast = Long.parseLong(objRanges[1]);
        //                         objLength = objLast - objOffset + 1;
        //                         isRange = true;
        //                     } else {
        //                         objLength = objSize;
        //                         isRange = false;
        //                     }

        //                     if (accOffset < offset) {
        //                         if (accOffset + objLength <= offset) {
        //                             accOffset += objLength;
        //                             continue;
        //                         }
        //                     }
                            
        //                     // check local path
        //                     if (DiskManager.getInstance().getLocalPath(objDiskId) != null) {
        //                         // get local
        //                         File partFile = new File(objPath);
        //                         try (FileInputStream fis = new FileInputStream(partFile)) {
        //                             if (isRange) {
        //                                 fis.skip(objOffset);
        //                             }
        //                             while (remaingLength > 0) {
        //                                 readBytes = 0;
        //                                 if (remaingLength < OSDConstants.MAXBUFSIZE) {
        //                                     readBytes = (int)remaingLength;
        //                                 } else {
        //                                     readBytes = OSDConstants.MAXBUFSIZE;
        //                                 }
        //                                 readLength = fis.read(buffer, 0, readBytes);

        //                                 socket.getOutputStream().write(buffer, 0, readLength);
        //                                 remaingLength -= readLength;
        //                             }
        //                         } catch (Exception e1) {
        //                             PrintStack.logging(logger, e1);
        //                         }
        //                     } else {
        //                         // get osd
        //                         OSDClient client = new OSDClient(DiskManager.getInstance().getOSDIP(objDiskId), OSDConfig.getInstance().getPort());
        //                         String partRange = null;
        //                         if (isRange) {
        //                             partRange = infos[3];
        //                         } else {
        //                             partRange = OSDConstants.EMPTY_STRING;
        //                         }
        //                         client.getPartInit(objPath, objSize, partRange, socket.getOutputStream());
        //                         client.getPart();
        //                     }
        //                 }
        //             }
        //         } else {
        //             while ((line = br.readLine()) != null) {
        //                 String[] infos = line.split(OSDConstants.COLON);
        //                 objDiskId = infos[0];
        //                 objPath = infos[1];
        //                 objSize = Long.parseLong(infos[2]);
        //                 if (infos.length > 3) {
        //                     String[] objRanges = infos[3].split(OSDConstants.DASH);
        //                     objOffset = Long.parseLong(objRanges[0]);
        //                     objLast = Long.parseLong(objRanges[1]);
        //                     objLength = objLast - objOffset + 1;
        //                     isRange = true;
        //                 } else {
        //                     objLength = objSize;
        //                     isRange = false;
        //                 }
        //                 remaingLength = objLength;
        //                 // check local path
        //                 if (DiskManager.getInstance().getLocalPath(objDiskId) != null) {
        //                     // get local
        //                     File partFile = new File(objPath);
        //                     try (FileInputStream fis = new FileInputStream(partFile)) {
        //                         if (isRange) {
        //                             fis.skip(objOffset);
        //                         }
        //                         while (remaingLength > 0) {
        //                             readBytes = 0;
        //                             if (remaingLength < OSDConstants.MAXBUFSIZE) {
        //                                 readBytes = (int)remaingLength;
        //                             } else {
        //                                 readBytes = OSDConstants.MAXBUFSIZE;
        //                             }
        //                             readLength = fis.read(buffer, 0, readBytes);
                                    
        //                             socket.getOutputStream().write(buffer, 0, readLength);
        //                             remaingLength -= readLength;
        //                         }
        //                     } catch (Exception e1) {
        //                         PrintStack.logging(logger, e1);
        //                     }
        //                 } else {
        //                     // get osd
        //                     OSDClient client = new OSDClient(DiskManager.getInstance().getOSDIP(objDiskId), OSDConfig.getInstance().getPort());
        //                     String partRange = null;
        //                     if (isRange) {
        //                         partRange = infos[3];
        //                     } else {
        //                         partRange = OSDConstants.EMPTY_STRING;
        //                     }
        //                     client.getPartInit(objPath, objSize, partRange, socket.getOutputStream());
        //                     client.getPart();
        //                 }
        //             }
        //         }
        //     } catch (Exception e) {
        //         PrintStack.logging(logger, e);
        //     }
        // }
    }
 
    private void completeMultipart(String[] headers) throws IOException, NoSuchAlgorithmException {
        logger.debug(OSDConstants.LOG_OSD_SERVER_COMPLETE_MULTIPART_START);
        // String path = headers[OsdData.PATH_INDEX];
        // String objId = headers[OsdData.OBJID_INDEX];
        // String versionId = headers[OsdData.VERSIONID_INDEX];
        // String key = headers[OsdData.COMPLETE_MULTIPART_KEY_INDEX];
        // String replication = headers[OsdData.COMPLETE_MULTIPART_REPLICATION_INDEX];
        // String replicaDiskId = headers[OsdData.COMPLETE_MULTIPART_REPLICA_DISKID_INDEX];
        // String partInfos = headers[OsdData.COMPLETE_MULTIPART_PARTNOS_INDEX];
        // logger.debug(OSDConstants.LOG_OSD_SERVER_COMPLETE_MULTIPART_INFO, path, objId, versionId, key, partInfos);
        
        // byte[] buffer = new byte[OSDConstants.MAXBUFSIZE];
        // MessageDigest md5er = MessageDigest.getInstance(OSDConstants.MD5, new OpenSSL4JProvider());
        // long totalLength = 0L;
        // long existFileSize = 0L;
        // long putSize = 0L;
        // long calSize = 0L;
        // CtrCryptoOutputStream encryptOS = null;
        // // CtrCryptoInputStream encryptIS = null;
        // String eTag = "";
        
        // String[] arrayPartInfo = partInfos.split(OSDConstants.COMMA);

        // SortedMap<Integer, Part> listPart = new TreeMap<Integer, Part>();
        // for (int i = 0; i < arrayPartInfo.length; i++) {
        //     if (Strings.isNullOrEmpty(arrayPartInfo[i])) {
        //         break;
        //     }
        //     Part part = new Part();
        //     String[] info = arrayPartInfo[i].split(OSDConstants.SLASH);
        //     logger.debug("part no : {}, diskId : {}, size : {}", info[0], info[1], info[2]);
        //     part.setPartNumber(Integer.parseInt(info[0]));
        //     part.setPrimaryDiskId(info[1]);
        //     part.setPartSize(Long.parseLong(info[2]));
        //     listPart.put(part.getPartNumber(), part);
        // }

        // File tmpFile = null;
        // File file = null;
        // File trashFile = null;

        // if (OSDConfig.getInstance().isCacheDiskpath()) {
        //     file = new File(OSDConfig.getInstance().getCacheDiskpath() + KsanUtils.makeObjPath(path, objId, versionId));
        //     tmpFile = new File(OSDConfig.getInstance().getCacheDiskpath() + KsanUtils.makeTempPath(path, objId, versionId));
        //     trashFile = new File(OSDConfig.getInstance().getCacheDiskpath() + KsanUtils.makeTrashPath(path, objId, versionId));
        // } else {
        //     file = new File(KsanUtils.makeObjPath(path, objId, versionId));
        //     tmpFile = new File(KsanUtils.makeTempPath(path, objId, versionId));
        //     trashFile = new File(KsanUtils.makeTrashPath(path, objId, versionId));
        // }
        // com.google.common.io.Files.createParentDirs(tmpFile);
        // com.google.common.io.Files.createParentDirs(file);

        // try (FileOutputStream tmpOut = new FileOutputStream(tmpFile)) {
        //     logger.debug("key : {}", key);
        //     if (key.equalsIgnoreCase(OSDConstants.STR_NULL)) {
        //         key = null;
        //     }
        //     if (!Strings.isNullOrEmpty(key)) {
        //         encryptOS = OSDUtils.initCtrEncrypt(tmpOut, key);
        //         // for each part object
        //         for (Iterator<Map.Entry<Integer, Part>> it = listPart.entrySet().iterator(); it.hasNext();) {
        //             Map.Entry<Integer, Part> entry = it.next();
        //             String partPath = DiskManager.getInstance().getLocalPath(entry.getValue().getPrimaryDiskId());
        //             if (!Strings.isNullOrEmpty(partPath)) {
        //                 // part is in local disk
        //                 logger.debug("key : {}, part : {}, diskID : {}, part path : {}", key, entry.getKey(), entry.getValue().getPrimaryDiskId(), partPath);
        //                 File partFile = null;
        //                 if (OSDConfig.getInstance().isCacheDiskpath()) {
        //                     partFile = new File(OSDConfig.getInstance().getCacheDiskpath() + KsanUtils.makePartPath(partPath, objId, String.valueOf(entry.getValue().getPartNumber())));
        //                 } else {
        //                     partFile = new File(KsanUtils.makePartPath(partPath, objId, String.valueOf(entry.getValue().getPartNumber())));
        //                 }

        //                 try (FileInputStream fis = new FileInputStream(partFile)) {
        //                     // encryptIS = OSDUtils.initCtrDecrypt(fis, key);
        //                     int readLength = 0;
        //                     while ((readLength = fis.read(buffer, 0, OSDConstants.MAXBUFSIZE)) != -1) {
        //                         totalLength += readLength;
        //                         encryptOS.write(buffer, 0, readLength);
        //                         // md5er.update(buffer, 0, readLength);
        //                     }
        //                     encryptOS.flush();
        //                 }
        //             } else {
        //                 partPath = DiskManager.getInstance().getPath(entry.getValue().getPrimaryDiskId());
        //                 String host = DiskManager.getInstance().getOSDIP(entry.getValue().getPrimaryDiskId());
        //                 OSDClient client = new OSDClient(host, OSDConfig.getInstance().getPort());
        //                 client.getPartInit(partPath, objId, String.valueOf(entry.getValue().getPartNumber()), entry.getValue().getPartSize(), encryptOS/*, md5er*/);
        //                 totalLength += client.getPart();
        //             }
        //         }
        //     } else {
        //         // for each part object
        //         for (Iterator<Map.Entry<Integer, Part>> it = listPart.entrySet().iterator(); it.hasNext();) {
        //             Map.Entry<Integer, Part> entry = it.next();
        //             String partPath = DiskManager.getInstance().getLocalPath(entry.getValue().getPrimaryDiskId());
        //             if (!Strings.isNullOrEmpty(partPath)) {
        //                 // part is in local disk
        //                 logger.debug("part : {}, diskID : {}, part path : {}", entry.getKey(), entry.getValue().getPrimaryDiskId(), partPath);
        //                 File partFile = null;
        //                 if (OSDConfig.getInstance().isCacheDiskpath()) {
        //                     partFile = new File(OSDConfig.getInstance().getCacheDiskpath() + KsanUtils.makePartPath(partPath, objId, String.valueOf(entry.getValue().getPartNumber())));
        //                 } else {
        //                     partFile = new File(KsanUtils.makePartPath(partPath, objId, String.valueOf(entry.getValue().getPartNumber())));
        //                 }
        //                 try (FileInputStream fis = new FileInputStream(partFile)) {
        //                     int readLength = 0;
        //                     while ((readLength = fis.read(buffer, 0, OSDConstants.MAXBUFSIZE)) != -1) {
        //                         totalLength += readLength;
        //                         tmpOut.write(buffer, 0, readLength);
        //                         // md5er.update(buffer, 0, readLength);
        //                     }
        //                     tmpOut.flush();
        //                 }
        //                 partFile.delete();
        //             } else {
        //                 partPath = DiskManager.getInstance().getPath(entry.getValue().getPrimaryDiskId());
        //                 String host = DiskManager.getInstance().getOSDIP(entry.getValue().getPrimaryDiskId());
        //                 OSDClient client = new OSDClient(host, OSDConfig.getInstance().getPort());
        //                 client.getPartInit(partPath, objId, String.valueOf(entry.getValue().getPartNumber()), entry.getValue().getPartSize(), tmpOut/*, md5er*/);
        //                 totalLength += client.getPart();
        //             }
        //         }
        //     }

        //     byte[] digest = md5er.digest();
        //     eTag = base16().lowerCase().encode(digest);
        // } catch (Exception e) {
        //     PrintStack.logging(logger, e);
        // }

        // logger.info("total length : {}", totalLength);

        // if (file.exists()) {
        //     File temp = new File(file.getAbsolutePath());
        //     logger.info("file is already exists : {}", file.getAbsolutePath());
        //     retryRenameTo(temp, trashFile);
        // }

        // KsanUtils.setAttributeFileReplication(tmpFile, replication, replicaDiskId);
        // retryRenameTo(tmpFile, file);
        // if (OSDConfig.getInstance().isCacheDiskpath()) {
        //     String fullPath = KsanUtils.makeObjPath(path, objId, versionId);
        //     Files.createSymbolicLink(Paths.get(fullPath), Paths.get(file.getAbsolutePath()));
        // }

        // sendData(eTag, totalLength);
        logger.debug(OSDConstants.LOG_OSD_SERVER_COMPLETE_MULTIPART_END);
    }

    private void abortMultipart(String[] headers) throws IOException {
        logger.debug(OSDConstants.LOG_OSD_SERVER_ABORE_MULTIPART_START);
        String path = headers[OsdData.PATH_INDEX];
        String objId = headers[OsdData.OBJID_INDEX];
        String partNos = headers[OsdData.ABORT_MULTIPART_PARTNOS];
        logger.debug(OSDConstants.LOG_OSD_SERVER_ABORE_MULTIPART_INFO, path, objId, partNos);
        String[] arrayPartNos = partNos.split(OSDConstants.COMMA);

        for (String partNo : arrayPartNos) {
            File partFile = new File(KsanUtils.makeTempPath(path, objId, partNo));
        
            if (!partFile.delete()) {
                logger.error(OSDConstants.LOG_OSD_SERVER_FAILED_FILE_DELETE, partFile.getName());
            }
        }
        logger.debug(OSDConstants.LOG_OSD_SERVER_ABORE_MULTIPART_END);
        logger.info(OSDConstants.LOG_OSD_SERVER_ABORE_MULTIPART_SUCCESS_INFO, path, objId, partNos);
    }

    // private String findOSD(String path) {
    //     for (SERVER server : diskpoolList.getDiskpool().getServers()) {
    //         for (DISK disk : server.getDisks()) {
    //             if (path.equals(disk.getPath())) {
    //                 return server.getIp();
    //             }
    //         }
    //     }

    //     return null;
    // }

    private void putRange(String[] headers) throws IOException {
        logger.debug(OSDConstants.LOG_OSD_SERVER_PUT_START);
        String path = headers[OsdData.PATH_INDEX];
        String objId = headers[OsdData.OBJID_INDEX];
        String versionId = headers[OsdData.VERSIONID_INDEX];
        Long offsetLong = Longs.tryParse(headers[OsdData.PUT_RANGE_OFFSEET_INDEX]);
        Long lengthLong = Longs.tryParse(headers[OsdData.PUT_RANGE_LENGTH_INDEX]);
        long offset = offsetLong == null ? 0 : offsetLong;
        long length = lengthLong == null ? 0 : lengthLong;
        String replication = headers[OsdData.PUT_RANGE_REPLICATION_INDEX];
        String replicaDiskID = headers[OsdData.PUT_RANGE_REPLICA_DISK_ID_INDEX];
        // String key = headers[OsdData.PUT_RANGE_KEY_INDEX];
        String mode  = headers[OsdData.PUT_RANGE_MODE_INDEX];

        logger.debug(OSDConstants.LOG_OSD_SERVER_PUT_RANGE_INFO, path, objId, versionId, offset, length, replication, mode);

        boolean isNoDisk = false;
        if (mode != null) {
            if (mode.equals(OSDConstants.PERFORMANCE_MODE_NO_DISK)) {
                isNoDisk = true;
            }
        }

        byte[] buffer = new byte[OSDConstants.MAXBUFSIZE];

        RandomAccessFile randomFile = null;
        String filePath = null;

        if (OSDConfig.getInstance().isCacheDiskpath()) {
            filePath = KsanUtils.makeObjPath(OSDConfig.getInstance().getCacheDiskpath() + path, objId, versionId);
            // File linkFile = new File(KsanUtils.makeObjPath(path, objId, versionId));
        } else {
            filePath = KsanUtils.makeObjPath(path, objId, versionId);
        }
        randomFile = new RandomAccessFile(filePath, "rw");
        if (offset > 0) {
            randomFile.seek(offset);
        }

        int readLength = 0;
        long remainLength = length;
        int readMax = (int) (length < OSDConstants.MAXBUFSIZE ? length : OSDConstants.MAXBUFSIZE);

        while ((readLength = socket.getInputStream().read(buffer, 0, readMax)) != -1) {
            remainLength -= readLength;
            if (!isNoDisk) {
                randomFile.write(buffer, 0, readLength);
            }
            if (remainLength <= 0) {
                break;
            }
            readMax = (int) (remainLength < OSDConstants.MAXBUFSIZE ? remainLength : OSDConstants.MAXBUFSIZE);
        }
        randomFile.close();
        File file = new File(filePath);
        KsanUtils.setAttributeFileReplication(file, replication, replicaDiskID);
        
        if (OSDConfig.getInstance().isCacheDiskpath()) {
            String linkPath = KsanUtils.makeObjPath(path, objId, versionId);
            File oldFile = new File(linkPath);
            if (oldFile.exists()) {
                oldFile.delete();
            }
            Files.createSymbolicLink(Paths.get(linkPath), Paths.get(file.getAbsolutePath()));
        }

        logger.info(OSDConstants.LOG_OSD_SERVER_PUT_SUCCESS_INFO, path, objId, versionId, length);
    }

    private void sendHeader(Socket socket, String header) throws IOException {
        OsdAuth.sendHeader(socket, header);
    }

    private void sendData(String ETag, long fileSize) throws IOException {
        String tail = OsdData.FILE + OsdData.DELIMITER + ETag + OsdData.DELIMITER + String.valueOf(fileSize);
        byte[] buffer = tail.getBytes(Constants.CHARSET_UTF_8);
        String strLength = Integer.toString(buffer.length);
        byte[] lengthBuffer = strLength.getBytes(Constants.CHARSET_UTF_8);

        byte length = (byte)lengthBuffer.length;
        socket.getOutputStream().write(length);
        socket.getOutputStream().write(lengthBuffer, 0, length);
        
        socket.getOutputStream().write(buffer, 0, buffer.length);
        socket.getOutputStream().flush();
        logger.debug("sendData : {}", tail);

        // int size = buffer.length;
        // logger.debug("sendData : {}", tail);
        // DataOutputStream so = new DataOutputStream(socket.getOutputStream());
        // so.writeInt(size);
        // so.write(buffer, 0, size);
        // so.flush();
    }      

    private OsdData receiveData(Socket socket) throws IOException {
        int length = socket.getInputStream().read();
        if (length == -1) {
            logger.info("socket {} EOF ...", socket.getRemoteSocketAddress().toString());
            return null;
        }
        byte[] lengthBuffer = new byte[length];
        int reads = socket.getInputStream().read(lengthBuffer, 0, length);
        if (reads == -1) {
            logger.info("socket {} EOF ...", socket.getRemoteSocketAddress().toString());
            return null;
        } else if (reads != length) {
            logger.error("socket {} read length error : {} != {}", socket.getRemoteSocketAddress().toString(), reads, length);
            return null;
        }

        String strLength = new String(lengthBuffer, StandardCharsets.UTF_8);

        length = Integer.parseInt(strLength);
        byte[] buffer = new byte[length];
        reads = socket.getInputStream().read(buffer, 0, length);
        if (reads == -1) {
            logger.info("socket {} EOF ...", socket.getRemoteSocketAddress().toString());
            return null;
        } else if (reads != length) {
            logger.error("socket {} read length error : {} != {}", socket.getRemoteSocketAddress().toString(), reads, length);
            return null;
        }

        String result = new String(buffer, 0, length, StandardCharsets.UTF_8);
        String[] ArrayResult = result.split(OsdData.DELIMITER, -1);

        OsdData data = new OsdData();
        switch (ArrayResult[0]) {
        case OsdData.FILE:
            data.setETag(ArrayResult[1]);
            data.setFileSize(Long.parseLong(ArrayResult[2]));
            return data;
        default:
            logger.error(OSDConstants.LOG_OSD_SERVER_UNKNOWN_DATA, ArrayResult[1]);
        }

        return null;
        // DataInputStream si = new DataInputStream(socket.getInputStream());
        // int size = si.readInt();
        // byte[] buffer = new byte[size];
        // si.read(buffer, 0, size);
        // String result = new String(buffer, 0, size);
        // String[] ArrayResult = result.split(OsdData.DELIMITER, -1);

        // OsdData data = new OsdData();
        // switch (ArrayResult[0]) {
        // case OsdData.FILE:
        //     data.setETag(ArrayResult[1]);
        //     data.setFileSize(Long.parseLong(ArrayResult[2]));
        //     return data;
        // default:
        //     logger.error(OSDConstants.LOG_OSD_SERVER_UNKNOWN_DATA, ArrayResult[1]);
        // }

        // return null;
    }

    private void retryRenameTo(File srcFile, File destFile) throws IOException {
        if (srcFile.exists()) {
            for (int i = 0; i < OSDConstants.RETRY_COUNT; i++) {
                if (srcFile.renameTo(destFile)) {
                    return;
                }
            }
            logger.error(OSDConstants.LOG_OSD_SERVER_FAILED_FILE_RENAME, srcFile.getAbsolutePath(), destFile.getAbsolutePath());
        }
    }
}
