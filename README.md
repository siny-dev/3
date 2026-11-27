# 3

Android 앱은 v1.0.0 (versionCode 1)으로 시작합니다. AutoUpdate 1.0.20과 AutoSync 0.1.13을 module-lock.json으로 고정하고, 각 앱의 app ID와 Android application ID를 생성합니다. 새로 만드는 앱은 별도의 시작 버전 1.0.0 / versionCode 1로 초기화됩니다.

## 새 앱 저장소 생성

`새 프로그램 만들기.cmd`에서 프로그램 이름과 모바일을 선택하면 앱별 소스 저장소가 만들어집니다. AutoUpdate 피드와 Android 후보 릴리스는 공용 `siny-dev/auto-update` 저장소의 `feeds/<app_id>/stable.json` 및 릴리스 자산으로 관리됩니다. 앱 안에는 이 앱 전용 피드 URL이 생성됩니다.

명령으로 실행하려면:
py -3 "C:\AI-Work\제작중인 프로그램\DesktopBasicTool\new_basic_program.py" --name "Alarm" --platform mobile

저장소 없이 시험할 때는 --local-only를 붙입니다. 기존 폴더나 GitHub 저장소를 덮어쓰지 않습니다. 한국어 이름은 AutoUpdate 규칙에 맞는 고유한 ASCII 저장소 이름으로 변환됩니다.

## 현재 연결 범위

- 생성한 앱은 고유 app ID, Android 패키지 ID, AutoUpdate 저장소의 앱별 피드 주소를 사용합니다. 첫 피드는 설치 버전 1.0.0을 가리킵니다.
- `Release-Mobile.cmd candidate 1.0.1 2`는 이 PC에서 서명 키를 처음 한 번 만들고 Windows DPAPI로 비밀번호를 보호한 뒤, 검증된 APK 후보를 올립니다. APK 서명 키는 앱 저장소 밖의 `%LOCALAPPDATA%\Siny\AndroidSigning\<app_id>`에 보관하며 저장소에 넣지 않습니다. 후보 메타데이터에는 재빌드할 수 있도록 정확한 소스 커밋과 소스 버전을 기록합니다.
- 후보를 확인한 뒤 `Release-Mobile.cmd promote candidate-1.0.1-2`를 실행하면 APK의 SHA-256·서명·앱 ID를 검증하고 앱별 안정 피드를 갱신합니다. 앱은 실행할 때와 포그라운드에서 10분마다 버전을 확인하고 다운로드가 끝나면 Android PackageInstaller에 자동 전달합니다. Android가 설치 허용이나 확인을 요구하면 운영체제 화면에서 승인해야 합니다.
- 앱의 `이전 안정 버전으로 복구` 메뉴에 버전을 등록하려면 `Release-Mobile.cmd rollback <이전-commit-or-tag>`를 실행합니다. 이 명령은 이전 소스를 Android가 허용하는 더 높은 versionCode로 다시 빌드하고, 패키지·서명·SHA-256을 검증해 앱의 복구 목록에 추가합니다. 활성 버전은 바꾸지 않습니다.
- 다음 안정 버전을 승격하면 등록된 복구 소스들을 새 안정 versionCode보다 높은 설치 코드로 다시 빌드해 목록을 갱신합니다. Android는 낮은 versionCode 설치를 거부하므로, 복구 APK도 현재 설치된 버전보다 높은 코드로 유지합니다. 새 후보 versionCode는 피드에 예약된 모든 설치 코드보다 높아야 합니다.
- 실제로 검증된 소스 버전은 `Release-Mobile.cmd mark-stable <source-versionCode>`로 표시합니다. 앱의 복구 목록에서 별표로 구분합니다. 기준 버전은 업데이트 승격 전에 기록하고, 이후에도 이전에 표시한 기준을 유지합니다.
- 긴급 패치는 확인된 후보를 `Release-Mobile.cmd emergency <candidate-tag> --message "긴급 수정 이유"`로 지정합니다. 앱은 이를 자동 다운로드하고 필수 업데이트 화면으로 전환합니다. 오류가 해결되면 `Release-Mobile.cmd clear-emergency`로 긴급 지정을 해제합니다. Android가 설치 허용 또는 확인을 요구할 때는 운영체제 승인이 필요합니다.
- 앱 화면과 업데이트 상태에 설치된 버전명·versionCode를 표시하며, 다운로드 SHA-256, APK 패키지, 버전 코드, 서명 인증서 오류를 각각 구분해 안내합니다. GitHub 릴리스 파일의 HTTPS 리디렉션은 제한된 횟수로 따라가되 HTTPS에서 HTTP로 내려가는 주소는 거부합니다.
- 서명 키를 잃으면 이미 설치된 앱과 업데이트 서명이 달라져 패치가 불가능합니다. 이 PC와 사용자 계정의 보안 백업을 유지해야 합니다.
- 새 앱 생성 시 H255 AutoSync HTTPS 서버 주소와 공개 TLS 신뢰 인증서를 자동 연결합니다. 생성된 앱별 로컬 빌드 프로필이 토큰을 임시 빌드 자산으로 전달하고, Android는 첫 실행 때 이를 Keystore로 암호화합니다. 프로필은 Git에 올리지 않습니다.
- server 모드 앱은 Gradle 빌드가 앱 ID·HTTPS 주소·로컬 토큰 프로필·TLS 인증서가 모두 일치하는지 검사합니다. 설정이 빠진 상태로 동기화가 안 되는 앱이 빌드되는 것을 막습니다.
- `--local-only`는 별도 명시한 시험 생성입니다. 기본 생성은 앱별 AutoSync 호스트 작업·저장소와 AutoUpdate 피드를 자동 등록합니다.
- Firebase와 사용자 데이터는 기본툴 저장소에 포함하지 않습니다.

## 빌드

build-mobile.cmd all

## Android 버전 배포

후보 APK를 공용 AutoUpdate GitHub 저장소의 prerelease로 올립니다. 버전 코드는 안정 피드보다 반드시 커야 합니다.

Release-Mobile.cmd candidate 1.0.1 2

후보 APK 검증 후 안정 피드를 승격합니다. 기존 복구 목록도 새 설치 versionCode에 맞춰 다시 빌드됩니다.

Release-Mobile.cmd promote candidate-1.0.1-2

이전 소스의 복구 옵션을 앱 메뉴에 추가하고, 실제로 안정된 소스 버전을 표시합니다. 긴급 후보는 필수 업데이트로 지정합니다.

Release-Mobile.cmd rollback <이전-commit-or-tag>
Release-Mobile.cmd mark-stable 1
Release-Mobile.cmd emergency candidate-my-app-v1.0.2-3 --message "필수 보안 수정"
