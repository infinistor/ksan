# KSAN : Software Defined Storage for Objects

⚠️ **v1.4.2 이하를 사용 중이면 v1.4.3으로 업데이트해 주십시오.** 인증 없이 데이터에 접근할 수 있는 보안 취약점을 수정했습니다. 업데이트 전에 [v1.4.3 보안 업데이트](#v143-보안-업데이트)를 확인해 주십시오.

## Overview

[KSAN](https://github.com/infinistor/ksan)은 대규모 오브젝트 스토리지 서비스를 안정적이며 효율적으로 제공하기 위해 설계된 소프트웨어 정의 오브젝트 스토리지 시스템입니다.

KSAN 시스템은 이중화를 고려한 Management Server(MGS) 타입의 ksanServer 집합과 스토리지 서비스의 성능 및 용량의 확장이 가능한 Storage Service 타입의 ksanServer 집합으로 구성할 수 있습니다.

![](images/ksansystem_2.png)

Management Server(MGS)는 이중화 구성을 권장하며, KSAN 시스템의 모든 서버와 서비스를 모니터링하고 관리하는 역할을 담당합니다. MGS Type의 ksanServer 클러스터는 필요에 따라 Storage Service Type의 ksanServer 클러스터와 완전히 분리하거나 함께 사용하실 수 있습니다.

ksanServer는 구성에 따라 다양한 역할을 할 수 있도록 설계되어 있습니다.


![](images/ksanserver.png)


ksanServer는 기본적으로 오브젝트 스토리지의 확장 가능한 서비스 프론트엔드 및 백엔드 저장장치의 역할을 하며, AWS S3 호환 서비스를 동시에 처리할 수 있도록 설계되어 있습니다. 또한 메타데이터를 보관하는 방식(예를 들어 MariaDB, MongoDB 등)에 따라 ksanServer 내에 메타데이터 저장소를 배치할 수 있습니다.

<br><br><br><br>

## Key Features

### 확장 가능한 오브젝트 스토리지

KSAN 시스템은 스케일-아웃 형태의 확장을 지원합니다.

관리자는 ksanServer를 KSAN 서비스의 중단없이 필요에 따라 추가할 수 있도록 설계되었습니다. 증설된 ksanServer의 OSD/OSDDISK를 기존 OSDDISK 그룹(Disk pool)에 편입하면 즉시 스토리지 풀이 확장됩니다. 또한 증설된 ksanServer의 GW는 기존 오브젝트 스토리지 서비스 풀에 즉시 참여 가능하며 서비스 대역폭을 확장하는 역할을 합니다.

<br><br>

### 업계 표준의 다양한 오브젝트 스토리지 서비스 API 지원

KSAN은 오브젝트 스토리지 서비스 시장에서 가장 널리 사용되는 오브젝트 스토리지 서비스 API와 호환성을 제공하여 기존 클라우드 기반의 어플리케이션의 수정없이 사용할 수 있게 합니다.

KSAN은 AWS S3 호환 API를 기본적으로 제공하고 개발 로드맵에 따라 Microsoft Azure API 및 Google Cloud API를 순차적으로 제공할 예정입니다.

현재 KSAN에서 지원하는 AWS S3 호환 API는 이 문서([S3 Compatible API List](http://vpn.pspace.com:3000/share/d3d24a01-5795-4398-8d90-6c7078efb227/doc/ksangw-s3-compatible-apis-YQ4FxMK0WO))를 참조해 주십시오.

현재 KSAN에서 지원하는 AZURE BLOB 호환 API는 이 문서([AZURE BLOB Compatible API List](http://vpn.pspace.com:3000/share/d3d24a01-5795-4398-8d90-6c7078efb227/doc/ksangw-blob-apis-2uUmS24H5E))를 참조해 주십시오.

ℹ️ Microsoft Azure API 및 Google Cloud API는 각각 2022년, 2023년에 단계적으로 공개 및 지원되었습니다.

ℹ️ Microsoft Azure API는 v1.2.0부터 지원합니다. Google Cloud Storage JSON API(`/storage/v1/`)는 v1.3.1부터 v1.4.2까지 제공했으며, 인증을 지원하지 않는 보안 문제로 v1.4.3부터 제공하지 않습니다.

<br><br>

### 미션 크리티컬 서비스에 즉시 도입 가능한 고가용성을 지원

KSAN 시스템은 메타데이터를 관리하기 위해 MariaDB와 같은 RDBMS와 MongoDB와 같은 NoSQL DB 등으로 구성할 수 있도록 설계되었으며, 각각의 지원 대상에 따라 최적화된 방식으로 DB 서비스의 고가용성을 지원합니다.

ℹ️ v1.1.0부터 MariaDB 또는 MongoDB 클러스터를 이용해 Object 메타데이터를 관리할 수 있습니다.

<br><br>

그리고 KSAN 시스템의 오브젝트 데이터는 서로 다른 OSD의 OSDDISK에 복제본을 배치 및 저장하는 방식으로 단일 지점의 물리적인 장애에 대응하도록 설계되었습니다. 또한 ksanGW는 HAProxy 등의 서비스 로드밸런서를 이용해 오브젝트 스토리지 서비스의 가용성을 보장할 수 있습니다.

또한 KSAN 시스템은 재해 상황에 대해서도 서비스 가용성을 보장할 수 있습니다. ksanReplicationManager 모듈은 ksanGW에서 기록하는 Service Log를 기반으로 다른 지역에 구축된 KSAN 시스템들 간의 오브젝트 데이터를 실시간으로 동기화하는 기능을 제공합니다.

ℹ️ 재해 상황에 대한 서비스 고가용성 지원을 위한 ksanReplicationManager 기능은 v1.2.0 부터 지원합니다.

<br><br>

### 유연하고 효율적인 저장 자원의 관리 지원

이더넷으로 연결된 ksanServer Cluster의 백엔드 저장 자원인 OSDDISK의 그룹(Disk pool)은 모든 사용자가 동시에 사용할 수 있습니다. 특정 버켓의 오브젝트를 삭제하면 즉시 해당 백엔드 저장 자원은 반환되며, 다른 버켓의 오브젝트 저장에 즉시 활용할 수 있습니다.

또한 1+1 복제 방식으로 OSDDISK에 분산 저장된 오브젝트 데이터를 특정 시간이 지나면 자동으로 Erasure Coding으로 처리해 더 적은 백엔드 저장 자원으로 오브젝트 데이터를 보관할 수 있도록 설계되었습니다.

ℹ️ KSAN의 Erasure Coding 기능은 v1.2.0 부터 지원합니다.


<br><br>

## v1.4.3 보안 업데이트

### 수정한 내용

| 항목 | 영향받는 버전 | 내용 |
|---|---|---|
| KVE-2026-3881 | v1.0.0 ~ v1.4.2 | ksanOSD가 인증 없이 서버의 파일을 읽고 쓰고 삭제할 수 있게 하던 문제를 수정했습니다. |
| KVE-2026-3882 | v1.2.0 ~ v1.4.2 | ksanGW의 Azure Blob 호환 포트(10000)에서 인증을 우회할 수 있던 문제를 수정했습니다. |
| KVE-2026-3901 | v1.0.0 ~ v1.4.2 | ksanGW가 객체 업로드(PUT) 요청의 서명을 확인하지 않던 문제를 수정했습니다. |
| GCS JSON API | v1.3.1 ~ v1.4.2 | 인증을 지원하지 않는 Google Cloud Storage JSON API(`/storage/v1/`)를 제거했습니다. |

같은 파트를 다시 올리거나 여러 파트를 동시에 올릴 때 멀티파트 업로드가 실패하거나 파트가 유실될 수 있던 문제도 함께 수정했습니다.

### 업데이트 전에 확인할 내용

* **모든 노드의 ksanGW와 ksanOSD를 함께 업데이트해야 합니다.** v1.4.3은 이전 버전의 ksanGW, ksanOSD와 통신할 수 없으므로 한 대씩 나누어 업데이트할 수 없습니다. 서비스를 멈출 수 있는 시간에 진행해 주십시오.
* 모든 노드의 `/usr/local/ksan/etc/ksanAgent.conf`에 있는 `PortalApiKey` 값이 같아야 합니다. 값이 없거나 다르면 ksanGW와 ksanOSD가 통신할 수 없습니다.
* Azure Blob 호환 API를 사용한다면 설정과 계정 키를 바꿔야 합니다. 아래 [Azure Blob 호환 API](#azure-blob-호환-api)를 참조해 주십시오.
* GCS JSON API를 사용한다면 S3 호환 API로 바꿔야 합니다.

### 업데이트 순서

1. 모든 노드의 ksanGW를 멈춘 뒤 ksanOSD를 멈춥니다.
2. 모든 노드의 ksanGW와 ksanOSD를 v1.4.3으로 교체합니다.
   * Docker로 설치한 경우: `/usr/local/ksan/etc/docker-compose/docker-compose.yml`에서 `infinistor/ksan-gw`와 `infinistor/ksan-osd`의 태그를 `1.4.3`으로 바꿉니다. 태그를 바꾸지 않으면 이전 버전이 계속 실행됩니다.
   * jar 파일로 설치한 경우: `/usr/local/ksan/sbin`의 `ksanGW.jar`와 `ksanOSD.jar`를 v1.4.3 설치 파일에 있는 파일로 바꿉니다.
3. 모든 노드의 ksanOSD를 시작한 뒤 ksanGW를 시작합니다.
4. 객체 업로드, 다운로드, 삭제가 되는지 확인합니다.

### 업데이트 후에 할 일

* ksanOSD 포트(기본 6300)와 Azure Blob 호환 포트(10000)는 방화벽으로 필요한 곳에서만 접근할 수 있게 해 주십시오. ksanOSD 포트는 스토리지 내부망에서만 열어야 합니다.
* ksanOSD 포트가 외부에서 접근할 수 있는 상태였다면 `PortalApiKey`, MQ 비밀번호, S3 사용자의 비밀 키가 유출되었을 수 있으므로 교체해 주십시오.

### Azure Blob 호환 API

* Azure Blob 호환 포트(10000)는 기본으로 열지 않습니다. 사용하려면 GW 설정에 `"azure": "on"`을 넣고 모든 ksanGW를 다시 시작해 주십시오.
* 계정 키는 S3 사용자의 **비밀 키**를 Base64로 인코딩한 값으로 바뀌었습니다. 클라이언트의 계정 키를 바꿔 주십시오.

### S3 클라이언트

* 서명이 올바르지 않은 업로드는 이제 `403`으로 거부합니다.
* `x-amz-content-sha256`에 본문의 SHA-256 값, `UNSIGNED-PAYLOAD`, `STREAMING-AWS4-HMAC-SHA256-PAYLOAD`를 사용할 수 있습니다. `-TRAILER`로 끝나는 값은 지원하지 않으며 업로드를 거부합니다.
* 최신 AWS SDK에서 업로드가 거부되면 체크섬 계산 설정(`request_checksum_calculation`)을 `when_required`로 바꿔 주십시오.

<br><br>

## KSAN 시작하기

* [Quick Start Guide](http://vpn.pspace.com:3000/share/d3d24a01-5795-4398-8d90-6c7078efb227/doc/quick-start-guide-rC1ZgcsjS3)
* [KSAN CLI Usage](http://vpn.pspace.com:3000/share/d3d24a01-5795-4398-8d90-6c7078efb227/doc/ksan-cli-usage-PMTp2vuLMK)
* [KSAN S3-Compatible APIs](http://vpn.pspace.com:3000/share/d3d24a01-5795-4398-8d90-6c7078efb227/doc/ksangw-s3-compatible-apis-YQ4FxMK0WO)
* [KSAN AZURE-Compatible BLOB APIs](http://vpn.pspace.com:3000/share/d3d24a01-5795-4398-8d90-6c7078efb227/doc/ksangw-blob-apis-2uUmS24H5E)

<br><br><br>

---

⚠️ 이 프로젝트는 결과물은 엔터프라이즈 기업 환경에서 검증되지 않았습니다. 상업적 이용에는 주의가 필요합니다.

ℹ️ 이 프로젝트를 교육에 활용하는 경우 연락해주시면 필요에 따라 기술지원을 제공해 드리겠습니다.

---

ℹ️ 이 프로젝트는 2021년도 정부(과학기술정보통신부)의 재원으로 정보통신기획평가원의 지원을 받아 수행된 연구임 (No.2021-0-00422)

ℹ️ This Project was supported by Institute of Information & communications Technology Planning & Evaluation (IITP) grant funded by the Korea government(MSIT) (No.2021-0-00422)

---
**Maintainers**<br>
PSPACE, Inc.<br>
ksan@pspace.co.kr<br>
https://pspace.com<br>
<br><br>
**Contributing**<br>
We welcome both companies and individuals to provide feedback and updates to this repository.
<br><br>
**Copyright**<br>
Copyright© 2021 PSPACE, Inc. All rights reserved.
<br><br>
