# GW (Ksan S3 gateway)

## 개요

### 용도
* AWS S3 호환 API를 처리

### 주요 AWS S3 호환 API ([S3 Compatible API](docs/s3-compatible-api.pdf))
* AbortMultipartUpload
* CompleteMultipartUpload
* CopyObject
* CreateBucket
* CreateMultipartUpload
* DeleteBucket
* DeleteBucketCors
* DeleteBucketEncryption
* DeleteBucketLifecycle
* DeleteBucketObjectLock
* DeleteBucketPolicy
* DeleteBucketReplication
* DeleteBucketTagging
* DeleteBucketWebsite
* DeleteObject
* DeleteObjects
* DeleteObjectTagging
* DeletePublicAccessBlock
* GetBucketAcl
* GetBucketCors
* GetBucketEncryption
* GetBucketLifecycleConfiguration
* GetBucketLocation
* GetBucketPolicy
* GetBucketPolicyStatus
* GetBucketReplication
* GetBucketTagging
* GetBucketVersioning
* GetBucketWebsite
* GetObject
* GetObjectAcl
* GetObjectLockConfiguration
* GetObjectRetention
* GetObjectTagging
* GetPublicAccessBlock
* HeadBucket
* HeadObject
* ListBuckets
* ListMultipartUploads
* ListObjects
* ListObjectsV2
* ListObjectVersions
* ListParts
* OptionsObject
* PutBucketAcl
* PutBucketCors
* PutBucketEncryption
* PutBucketLifecycleConfiguration
* PutBucketPolicy
* PutBucketReplication
* PutBucketTagging
* PutBucketVersioning
* PutBucketWebsite
* PutObject
* PutObjectAcl
* PutObjectLockConfiguration
* PutObjectTagging
* PutPublicAccessBlock

## 실행 예시(CLI)
```bash
java -jar -Dlogback.configurationFile=/usr/local/ksan/etc/ksanGW_log_conf.xml ksanGW.jar &
```

## 보안 (KVE-2026-3882)
* Azure Blob 호환 포트(10000)는 기본으로 열지 않습니다. 사용하려면 GW 설정에 `"azure": "on"`을 넣고 모든 GW를 다시 시작하세요.
* 모든 요청에 SharedKey 서명이 필요하며, 컨테이너의 소유자만 접근할 수 있습니다. 익명 접근은 지원하지 않습니다.
* Azure 계정 키는 S3 사용자의 **비밀 키**를 Base64로 인코딩한 값입니다. 이전 버전은 액세스 키로 만들었으므로 클라이언트의 계정 키를 바꿔야 합니다.
* 이 포트는 HTTP만 지원하므로 방화벽으로 필요한 곳에서만 접근할 수 있게 하세요.

## 로그 파일
* 설정 파일 : ksanGW_log_conf.xml (/usr/local/ksan/etc/ksanGW_log_conf.xml)
* 로그 파일 위치
  * /var/log/ksan/gw/gw.log

## 구동 환경

* OS : CentOS Linux release 7.5 이상
* JDK : 11 이상

## How to Build

### Maven 설치
* Maven이 설치되어 있는지 확인해야 합니다.

* <kbd>mvn -v</kbd> 로 설치되어 있는지 확인하세요.

* 설치가 되어 있지 않으면 다음 명령어로 설치를 해야 합니다. <br> 
<kbd>sudo apt install maven</kbd>

### Build
* gw를 build하기 위해서 ksan-libs.jar, ksan-objmanager.jar가 필요합니다. 
```bash
cd ksan/core/src/com/pspace/ifs/ksan/libs
mvn clean package
mvn install
cd ksan/core/src/com/pspace/ifs/ksan/objmanager
mvn clean package
mvn install
```
* pom.xml 파일이 있는 위치(ksan/core/src/com/pspace/ifs/ksan/gw)에서 <kbd>mvn package</kbd> 명령어를 입력하시면 빌드가 되고, 빌드가 완료되면 target 폴더에 ksanGW.jar가 생성됩니다.
```bash
cd ksan/core/src/com/pspace/ifs/ksan/gw
mvn clean package
```

## How to Use (빌드한 경우)

* GW를 실행시키기 위하여 필요한 파일은 2개입니다.
```bash
ksan/core/src/com/pspace/ifs/ksan/gw/target/ksanGW.jar // 소스 빌드 후, 생성된 실행 파일	
ksan/core/src/com/pspace/ifs/ksan/gw/ksanGW_log_conf.xml //log 설정 파일
``` 
* ksanGW.jar를 /usr/local/ksan/sbin 에 복사합니다.
* ksanGW_log_conf.xml를 /usr/local/ksan/etc 에 복사합니다.

* ksanGW.jar의 실행 권한을 확인합니다.
 * ksanGW.jar의 실행 권한이 없는 경우 실행권한을 부여합니다. <br>
 <kbd>chmod +x ksanGW.jar</kbd>
 
* ksanGW.jar를 실행합니다. (/usr/local/ksan/sbin)
<kbd>java -jar -Dlogback.configurationFile=/usr/local/ksan/etc/ksanGW_log_conf.xml ksanGW.jar &</kbd>
