<#
.SYNOPSIS
    预置演示账号与示例数据（P0-6）。

.DESCRIPTION
    幂等脚本：确保演示账号 demo/demo123 存在，导入 demo-notes.json 中的 48 篇示例笔记
    （6 个主题：检索增强 / 大模型基础 / Agent 与工具 / 微调与对齐 / 知识图谱 / 工程部署，
    每个主题 8 篇，主题之间埋了跨主题引用，用来演示多跳链路），
    并逐篇调用解析接口生成知识图谱。重复执行不会产生重复笔记（按标题判断）；
    已解析的笔记默认跳过解析，若想按最新正文重新生成，加 -Reset 清空后再跑。

.PARAMETER BaseUrl
    后端地址，默认 http://127.0.0.1:8080。

.PARAMETER Reset
    先删除演示账号下所有笔记（会级联清理图谱），再重新导入并解析。

.PARAMETER SkipParse
    只导入笔记，不调用解析接口（调试图谱前先用它快速建数据）。

.PARAMETER ParseIntervalSeconds
    两次解析之间的最小间隔。解析限流是 5 次/分钟，默认 13 秒可稳定避开 429。

.EXAMPLE
    .\scripts\seed-demo.ps1

.EXAMPLE
    .\scripts\seed-demo.ps1 -Reset
#>
[CmdletBinding()]
param(
    [string]$BaseUrl = 'http://127.0.0.1:8080',
    [string]$Username = 'demo',
    [string]$Password = 'demo123',
    [switch]$Reset,
    [switch]$SkipParse,
    [int]$ParseIntervalSeconds = 13
)

$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch {}

function Write-Step([string]$Message) {
    Write-Host ("[{0}] {1}" -f (Get-Date -Format 'HH:mm:ss'), $Message)
}

$notesFile = Join-Path $PSScriptRoot 'demo-notes.json'
if (-not (Test-Path -LiteralPath $notesFile)) {
    throw "找不到示例笔记文件：$notesFile（请与脚本放在同一目录）"
}
$demoNotes = Get-Content -LiteralPath $notesFile -Raw -Encoding UTF8 | ConvertFrom-Json
if (-not $demoNotes -or $demoNotes.Count -eq 0) { throw "示例笔记文件为空：$notesFile" }

# ---------------------------------------------------------------------------
# HTTP 封装：返回统一结构，4xx/5xx 不抛异常，由调用方判断
# ---------------------------------------------------------------------------
function Invoke-Api {
    param(
        [string]$Method = 'GET',
        [string]$Path,
        [string]$Token,
        [string]$BodyJson,
        [int]$TimeoutSec = 300
    )

    $headers = @{}
    if ($Token) { $headers['Authorization'] = "Bearer $Token" }

    $request = @{
        Uri         = "$BaseUrl$Path"
        Method      = $Method
        TimeoutSec  = $TimeoutSec
    }
    if ($headers.Count -gt 0) { $request['Headers'] = $headers }
    if (-not [string]::IsNullOrEmpty($BodyJson)) {
        $request['Body'] = [System.Text.Encoding]::UTF8.GetBytes($BodyJson)
        $request['ContentType'] = 'application/json; charset=utf-8'
    }

    try {
        $resp = Invoke-WebRequest @request
        return [pscustomobject]@{
            Ok        = $true
            Status    = [int]$resp.StatusCode
            Data      = ($resp.Content | ConvertFrom-Json)
            ErrorText = ''
        }
    } catch {
        $status = 0
        try {
            if ($_.Exception.Response) { $status = [int]$_.Exception.Response.StatusCode }
        } catch { }
        $body = $null
        try { $body = $_.ErrorDetails.Message | ConvertFrom-Json } catch { }
        return [pscustomobject]@{
            Ok        = $false
            Status    = $status
            Data      = $body
            ErrorText = $_.Exception.Message
        }
    }
}

# ---------------------------------------------------------------------------
# 账号准备
# ---------------------------------------------------------------------------
function Get-DemoToken {
    $loginBody = @{ username = $Username; password = $Password } | ConvertTo-Json -Compress
    $login = Invoke-Api -Method POST -Path '/api/auth/login' -BodyJson $loginBody

    if ($login.Ok) { return $login.Data.data.token }

    Write-Step "登录失败（HTTP $($login.Status)），尝试注册演示账号 $Username ..."
    $regBody = @{ username = $Username; password = $Password } | ConvertTo-Json -Compress
    $reg = Invoke-Api -Method POST -Path '/api/auth/register' -BodyJson $regBody
    if (-not $reg.Ok) {
        $msg = if ($reg.Data -and $reg.Data.msg) { $reg.Data.msg } else { $reg.ErrorText }
        throw "注册演示账号失败（HTTP $($reg.Status)）：$msg"
    }

    $login = Invoke-Api -Method POST -Path '/api/auth/login' -BodyJson $loginBody
    if ($login.Ok) { return $login.Data.data.token }
    throw "注册成功但登录失败：$($login.ErrorText)"
}

# ---------------------------------------------------------------------------
# 笔记操作
# ---------------------------------------------------------------------------
function Get-DemoNotes([string]$Token) {
    $r = Invoke-Api -Method GET -Path '/api/notes?page=1&size=200' -Token $Token
    if (-not $r.Ok) { throw "获取笔记列表失败（HTTP $($r.Status)）：$($r.ErrorText)" }
    return @($r.Data.data)
}

function Remove-DemoNote([string]$Token, $Note) {
    for ($attempt = 1; $attempt -le 6; $attempt++) {
        $r = Invoke-Api -Method DELETE -Path "/api/notes/$($Note.id)" -Token $Token
        if ($r.Ok) { return $true }
        if ($r.Status -eq 409) {
            Write-Step "  《$($Note.title)》正在解析中，等待 10 秒后重试删除 ..."
            Start-Sleep -Seconds 10
            continue
        }
        throw "删除笔记《$($Note.title)》(id=$($Note.id)) 失败（HTTP $($r.Status)）"
    }
    throw "删除笔记《$($Note.title)》多次重试仍失败"
}

function New-DemoNote([string]$Token, $Note) {
    $body = @{ title = $Note.title; content = $Note.content } | ConvertTo-Json -Compress
    $r = Invoke-Api -Method POST -Path '/api/notes' -Token $Token -BodyJson $body
    if (-not $r.Ok) { throw "创建笔记《$($Note.title)》失败（HTTP $($r.Status)）" }
    return [pscustomobject]@{ id = [long]$r.Data.data.id; title = $r.Data.data.title; status = $r.Data.data.status }
}

function Invoke-NoteParse([string]$Token, [long]$NoteId) {
    for ($attempt = 1; $attempt -le 4; $attempt++) {
        $r = Invoke-Api -Method POST -Path "/api/notes/$NoteId/parse" -Token $Token
        if ($r.Ok) {
            return [pscustomobject]@{
                Ok        = $true
                NodeCount = [int]$r.Data.data.nodeCount
                EdgeCount = [int]$r.Data.data.edgeCount
                Cached    = [bool]$r.Data.data.cached
            }
        }

        $msg = ''
        if ($r.Data -and $r.Data.msg) { $msg = [string]$r.Data.msg }

        if ($r.Status -eq 429) {
            $wait = 61
            if ($msg -match '(\d+)\s*秒') { $wait = [int]$Matches[1] + 2 }
            Write-Step "  触发解析限流，等待 $wait 秒后重试 ..."
            Start-Sleep -Seconds $wait
            continue
        }
        if ($r.Status -eq 409) {
            Write-Step "  该笔记正在解析中（409），等待 15 秒后重试 ..."
            Start-Sleep -Seconds 15
            continue
        }
        return [pscustomobject]@{ Ok = $false; Status = $r.Status; Msg = $msg; ErrorText = $r.ErrorText }
    }
    return [pscustomobject]@{ Ok = $false; Status = -1; Msg = '重试次数耗尽'; ErrorText = '' }
}

# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------
Write-Step "检查后端：$BaseUrl"
$probe = Invoke-Api -Method GET -Path '/api/graph/stats'
if (-not $probe.Ok -and $probe.Status -eq 0) {
    throw "无法连接后端 $BaseUrl，请先在 demo 目录执行 mvn spring-boot:run"
}

$token = Get-DemoToken
Write-Step "演示账号就绪：$Username"

$existing = @(Get-DemoNotes $token)
Write-Step "演示账号当前有 $($existing.Count) 篇笔记"

if ($Reset) {
    Write-Step '-Reset：清空演示账号的笔记与图谱 ...'
    foreach ($n in $existing) {
        if (Remove-DemoNote $token $n) { Write-Step "  已删除《$($n.title)》(id=$($n.id))" }
    }
    Start-Sleep -Seconds 2
    $existing = @()
    Write-Step '清空完成'
}

$byTitle = @{}
foreach ($n in $existing) { $byTitle[$n.title] = $n }

$pending = @()
$createdCount = 0
$reusedCount = 0
foreach ($note in $demoNotes) {
    if ($byTitle.ContainsKey($note.title)) {
        $reusedCount++
        $pending += [pscustomobject]@{ id = [long]$byTitle[$note.title].id; title = $note.title; status = $byTitle[$note.title].status }
    } else {
        $createdNote = New-DemoNote $token $note
        $createdCount++
        $pending += $createdNote
        Write-Step "已创建《$($note.title)》(id=$($createdNote.id))"
    }
}
Write-Step "笔记准备完成：新建 $createdCount 篇，复用 $reusedCount 篇"

$parsedNow = 0
$cachedHits = 0
$skipped = 0
$failures = @()

if ($SkipParse) {
    Write-Step '-SkipParse：跳过解析'
} else {
    $lastParseTime = $null
    for ($i = 0; $i -lt $pending.Count; $i++) {
        $n = $pending[$i]
        $label = "[$($i + 1)/$($pending.Count)]"

        if ($n.status -eq 'parsed') {
            $skipped++
            Write-Step "$label《$($n.title)》已是已解析状态，跳过"
            continue
        }

        if ($null -ne $lastParseTime) {
            $elapsed = ((Get-Date) - $lastParseTime).TotalSeconds
            $need = $ParseIntervalSeconds - $elapsed
            if ($need -gt 0) { Start-Sleep -Milliseconds ([int]($need * 1000)) }
        }

        Write-Step "$label 解析《$($n.title)》(id=$($n.id)) ..."
        $lastParseTime = Get-Date
        $res = Invoke-NoteParse $token $n.id

        if ($res.Ok) {
            if ($res.Cached) {
                $cachedHits++
                Write-Step "  命中解析缓存：$($res.NodeCount) 个实体 / $($res.EdgeCount) 条关系"
            } else {
                $parsedNow++
                Write-Step "  解析成功：$($res.NodeCount) 个实体 / $($res.EdgeCount) 条关系"
            }
        } else {
            $failures += [pscustomobject]@{ title = $n.title; id = $n.id; status = $res.Status; msg = $res.Msg }
            Write-Step "  解析失败（HTTP $($res.Status)）：$($res.Msg)"
        }
    }
}

# ---------------------------------------------------------------------------
# 验收
# ---------------------------------------------------------------------------
Write-Step '---------- 结果核对 ----------'
$stats = Invoke-Api -Method GET -Path '/api/graph/stats' -Token $token
if ($stats.Ok) {
    $d = $stats.Data.data
    Write-Step "图谱规模：$($d.nodeCount) 个实体 / $($d.relationCount) 条关系 / 孤立实体 $($d.isolatedNodeCount)"

    $labels = @($d.labelStats | ForEach-Object { "$($_.label)=$($_.count)" })
    if ($labels.Count -gt 0) { Write-Step ("实体标签：" + ($labels -join ', ')) }

    $rels = @($d.relationStats | ForEach-Object { "$($_.relation)=$($_.count)" })
    if ($rels.Count -gt 0) { Write-Step ("关系类型：" + ($rels -join ', ')) }

    $tops = @($d.topNodes | Select-Object -First 5 | ForEach-Object { "$($_.name)($($_.label), 度数 $($_.degree))" })
    if ($tops.Count -gt 0) { Write-Step ("枢纽实体 TOP5：" + ($tops -join ' / ')) }
} else {
    Write-Step "获取图谱统计失败（HTTP $($stats.Status)）"
}

$overview = Invoke-Api -Method GET -Path '/api/graph/overview?limit=200' -Token $token
if ($overview.Ok) {
    $g = $overview.Data.data
    Write-Step "图谱概览：返回 $($g.nodes.Count) 个节点 / $($g.edges.Count) 条边，totalNodes=$($g.totalNodes)，truncated=$($g.truncated)"
}

$after = @(Get-DemoNotes $token)
$statusGroups = $after | Group-Object status | ForEach-Object { "$($_.Name)=$($_.Count)" }
Write-Step ("笔记状态：" + ($statusGroups -join ', '))

if ($failures.Count -gt 0) {
    Write-Step "解析失败 $($failures.Count) 篇，可稍后重跑脚本（已解析的会自动跳过）："
    foreach ($f in $failures) { Write-Step "  - 《$($f.title)》HTTP $($f.status) $($f.msg)" }
    exit 1
}

if ($SkipParse) {
    Write-Step '完成（-SkipParse 模式，未解析）'
    exit 0
}

$parsedTotal = @($after | Where-Object { $_.status -eq 'parsed' }).Count
$nodeCount = 0
$relationCount = 0
if ($stats.Ok) {
    $nodeCount = [int]$stats.Data.data.nodeCount
    $relationCount = [int]$stats.Data.data.relationCount
}
if ($nodeCount -ge 150 -and $relationCount -ge 250) {
    Write-Step "完成：$parsedTotal 篇笔记已解析，图谱达到验收线（实体 ≥150 且关系 ≥250）"
} else {
    Write-Step "完成：$parsedTotal 篇笔记已解析，但图谱未达到验收线（实体 $nodeCount/150，关系 $relationCount/250），请检查解析结果"
    exit 1
}
