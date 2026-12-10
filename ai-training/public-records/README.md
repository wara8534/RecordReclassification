# Qwen3-4B 공개재분류 미세조정

공공기록물법 제35조의 이관 전 재분류, 비공개 기록물의 정기 재분류, 30년 공개 원칙과 예외, 연장 심의, 생산기관 의견 청취를 가상 기록물에 적용합니다. 공개 범위 판단에는 정보공개법 제9조의 비공개 대상과 제14조의 부분 공개 기준을 함께 사용했습니다.

- [공공기록물법 제35조, 법률 제21066호, 2025년 10월 1일 시행](https://www.law.go.kr/lsLinkCommonInfo.do?chrClsCd=010202&lsJoLnkSeq=1028019781)
- [정보공개법 제9조 및 제14조, 법률 제19408호, 2023년 11월 17일 시행](https://www.law.go.kr/LSW/lsInfoP.do?ancYnChk=0&lsId=001357)

`train.jsonl`의 16건과 `evaluation.jsonl`의 평가용 8건은 조문을 바탕으로 작성한 합성 사례입니다. 현재 평가는 분류 결과, 정보공개법 제9조의 적용 호수, 근거 ID, 관련 조문 언급 여부를 확인합니다. 실제 기록물에서의 정확도와 개별 사유의 법률적 타당성은 별도 검토가 필요합니다.

## 재현

Python 3.12와 CUDA를 사용합니다. RTX 4060에서는 PyTorch 2.7.1 CUDA 12.6 빌드, Transformers 4.57.6, PEFT 0.18.1, Accelerate 1.12.0, bitsandbytes 0.49.2를 사용했습니다. `--base`에는 공식 Qwen3-4B Safetensors 및 토크나이저가 있는 로컬 폴더를 지정합니다. [학습에 사용한 Qwen3-4B 리비전](https://huggingface.co/Qwen/Qwen3-4B/tree/1cfa9a7208912126459214e8b04321603b3df60c)

```powershell
.\target\qwen-legal\venv\Scripts\python.exe .\ai-training\public-records\train.py `
  --base .\target\qwen-legal\base --output .\target\qwen-legal\adapter --epochs 4
```

학습이 끝나면 출력 폴더에 PEFT 어댑터와 기본 모델 대비 평가 결과인 `evaluation.json`이 생성됩니다. 학습과 평가는 로컬 가중치를 읽습니다.

## 실무자 검토 결과로 학습

1. 저장소 루트에서 `.\run.ps1 -Ai`로 기록온을 실행합니다. 첨부로 판단해야 하는 기록물은 파일을 연결하고 AI 검토를 실행합니다.
2. 해당 행의 개별 검토에서 최종 공개구분과 판단근거를 입력합니다. 부분공개·비공개에는 실제 적용한 호수를 입력합니다. **검토 완료**를 선택하고 **검토 결과 적용**을 누르면 사례가 로컬 학습 대기열에 자동 등록됩니다. 제출 내용을 수정해 다시 적용하면 같은 원본 파일의 같은 행에 대한 사례를 갱신합니다.
3. 화면의 자동 학습 상태를 확인합니다. 변경이 15초 동안 없으면 학습을 시작합니다. GPU 메모리가 부족할 때는 대기열을 유지하고 2분 뒤 다시 시도합니다. 이미 실행 중인 Qwen의 사용 메모리도 가용량에 영향을 줍니다.

사례는 `.recordon-training/cases`에 저장됩니다. 등록하는 값은 가림 처리한 모델 입력과 담당자가 확정한 분류·호수·판단 사유입니다. 근거 ID는 담당자가 직접 확정하지 않으므로 자동 사례의 정답으로 사용하지 않습니다. 원본 첨부 파일은 학습 폴더에 복사하지 않습니다. 패턴 가림이 모든 민감정보를 식별할 수 있는 것은 아니므로, 실무 데이터는 해당 PC에서 학습에 사용할 수 있는 자료로 제한합니다.

첨부 없이 수동으로 완료한 경우 엑셀에 판단에 쓸 본문이 있으면 사례를 만들 수 있습니다. 첨부가 연결된 경우에는 해당 첨부를 포함한 모델 입력이 있어야 합니다. 분석이 여러 구간으로 나뉜 기록물은 최종 종합 입력을 사용합니다. **AI 추천 일괄 검토완료**로 복사된 답변은 개별 검토에서 담당자가 확인하고 적용한 뒤 학습에 사용합니다.

학습기는 확정 사례를 모아 기본 Qwen3-4B에서 LoRA를 1회 학습하고, 별도 합성 8건에서 이전 기본 모델과 비교합니다. 평가 보고서와 어댑터는 `.recordon-training/runs/<실행 ID>`에 생기고 `latest.json`에서 최신 경로를 확인할 수 있습니다. 진행 로그는 `.recordon-training/training.log`에 저장됩니다. 실행 중인 Qwen은 설정된 모델을 계속 사용합니다. 새 어댑터는 평가 후 GGUF로 변환하여 시험 서버에 연결할 수 있습니다.

현재 Windows 기본값은 `target/qwen-legal/venv/Scripts/python.exe`와 `target/qwen-legal/base`입니다. 다른 위치에 설치했다면 `RECORDON_TRAINING_PYTHON`, `RECORDON_TRAINING_BASE`를 지정합니다. 학습 결과 폴더는 `RECORDON_TRAINING_ROOT`로 지정할 수 있습니다.

이전에 내려받은 근거 라벨 포함 JSONL은 `train.py --feedback <파일>`로 별도 학습할 수 있습니다. `--validation-feedback <파일>`로 별도 평가 데이터를 지정하거나 기존 그룹 분할을 사용합니다.

로컬 `llama.cpp` 소스에 포함된 변환기로 새 어댑터를 변환할 수 있습니다.

```powershell
$trainRoot = '.\target\qwen-legal'
$python = "$trainRoot\venv\Scripts\python.exe"
$latest = Get-Content .\.recordon-training\latest.json -Raw | ConvertFrom-Json
$adapter = (Resolve-Path (Join-Path '.\.recordon-training' $latest.adapter)).Path
& $python "$trainRoot\llama.cpp-b12282\convert_lora_to_gguf.py" `
  --base "$trainRoot\base" --outtype f16 --outfile "$adapter\recordon-feedback-f16.gguf" $adapter
```

아래 시험 실행 명령에서 `--lora`에 새 GGUF의 절대 경로를 지정하고, 시험용 기록온을 시작할 때 `RECORDON_AI_QWEN_URL=http://127.0.0.1:8182`로 지정합니다.

## GGUF 어댑터 시험 실행

Windows 로컬 Qwen 설치의 `models/public-records-article35`에 GGUF 어댑터와 비교 평가 결과가 있습니다. 다음 명령은 Qwen 폴더에서 CPU 시험 서버를 포트 8182로 실행합니다.

```powershell
.\runtime\llama-server.exe --model .\models\Qwen3-4B-Q4_K_M.gguf `
  --lora .\models\public-records-article35\recordon-article35-f16.gguf `
  --host 127.0.0.1 --port 8182 --alias recordon-qwen --n-gpu-layers 0 `
  --ctx-size 32768 --parallel 1 --no-context-shift --jinja --offline
```
