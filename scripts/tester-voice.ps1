function Get-TesterVoiceProvider($Catalog, [string]$Id) {
    $provider = $Catalog.providers | Where-Object { $_.id -ceq $Id } | Select-Object -First 1
    if (-not $provider.implemented -or $null -eq $provider.version) {
        throw 'An imported voice provider is not available in this build.'
    }
    return $provider
}

function Set-TesterVoicePriceDraft($Provider, $Points) {
    $body = @{
        expectedPublishedRevision=$Provider.publishedPrice.revision
        expectedDraftRevision=$Provider.draftPrice.revision
        points=$Points
    }
    Invoke-TesterAdmin "/voice-providers/$($Provider.id)/price-draft" $body -Method PUT
}

function Restore-TesterVoiceConfig($Config) {
    if (-not $Config) { return }
    if ($Config.providers -isnot [array] -or $Config.managedRouting -isnot [bool]) {
        throw 'The tester voice configuration is invalid.'
    }
    $ids = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($entry in $Config.providers) {
        if ($entry.id -cnotmatch '^[a-z][a-z0-9-]{0,63}$' -or -not $ids.Add($entry.id) -or
            $entry.enabled -isnot [bool] -or ($entry.enabled -and (-not $entry.apiKey -or $null -eq $entry.publishedPoints))) {
            throw 'The tester voice configuration contains an invalid provider.'
        }
    }
    if ($Config.activeId -and -not ($Config.providers | Where-Object { $_.id -ceq $Config.activeId -and $_.enabled })) {
        throw 'The tester voice configuration contains an invalid default model.'
    }
    $reason = '导入测试交付包语音配置'
    $catalog = Invoke-TesterAdmin '/voice-providers'
    foreach ($entry in $Config.providers) {
        $id = $entry.id
        $provider = Get-TesterVoiceProvider $catalog $id
        if ($entry.apiKey -and -not $provider.configured) {
            $catalog = Invoke-TesterAdmin "/voice-providers/$id" @{
                version=$provider.version; apiKey=$entry.apiKey; workspaceId=$entry.workspaceId; reason=$reason
            } -Method PUT
            $provider = Get-TesterVoiceProvider $catalog $id
        }
        if ($null -ne $entry.publishedPoints -and $provider.publishedPrice.points -ne $entry.publishedPoints) {
            if ($provider.draftPrice.points -ne $entry.publishedPoints) {
                $catalog = Set-TesterVoicePriceDraft $provider $entry.publishedPoints
                $provider = Get-TesterVoiceProvider $catalog $id
            }
            $catalog = Invoke-TesterAdmin "/voice-providers/$id/price-publish" @{
                expectedPublishedRevision=$provider.publishedPrice.revision
                expectedDraftRevision=$provider.draftPrice.revision
                reason=$reason
            }
            $provider = Get-TesterVoiceProvider $catalog $id
        }
        if ($null -ne $entry.draftPoints -and $provider.draftPrice.points -ne $entry.draftPoints) {
            $catalog = Set-TesterVoicePriceDraft $provider $entry.draftPoints
            $provider = Get-TesterVoiceProvider $catalog $id
        }
        if ($provider.enabled -ne $entry.enabled) {
            $catalog = Invoke-TesterAdmin "/voice-providers/$id/availability" @{
                version=$provider.version; enabled=$entry.enabled; reason=$reason
            } -Method PUT
        }
    }
    if ($Config.activeId -and $catalog.activeId -cne $Config.activeId) {
        $provider = Get-TesterVoiceProvider $catalog $Config.activeId
        $null = Invoke-TesterAdmin "/voice-providers/$($provider.id)/activate" @{ version=$provider.version; reason=$reason }
    } elseif ($Config.managedRouting -and -not $Config.activeId) {
        # Recreate managed routing with all models closed. The default-setting API also enables the selected model.
        $configured = $Config.providers | Where-Object { $_.apiKey -and $null -ne $_.publishedPoints } | Select-Object -First 1
        if ($configured) {
            $provider = Get-TesterVoiceProvider $catalog $configured.id
            $catalog = Invoke-TesterAdmin "/voice-providers/$($provider.id)/activate" @{ version=$provider.version; reason=$reason }
            $provider = Get-TesterVoiceProvider $catalog $configured.id
            $null = Invoke-TesterAdmin "/voice-providers/$($provider.id)/availability" @{
                version=$provider.version; enabled=$false; reason=$reason
            } -Method PUT
        }
    }
}
