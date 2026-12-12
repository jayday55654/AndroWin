package com.jayday.androwin

import java.io.File

/**
 * Unattended Windows 11 ARM64 provisioning, in the spirit of WinBoat.
 *
 * We build a tiny virtual FAT drive that Windows Setup auto-detects:
 *
 *   unattend_oem/
 *     autounattend.xml  -> answer file: LabConfig bypass, GPT layout, generic key,
 *                          local account, RDP, first-logon script
 *     setup.ps1         -> guest configuration (RDP, RemoteApp, firewall, agent task)
 *     agent.ps1         -> HttpListener on :7148 serving /health and /apps
 *
 * Only short 8.3-safe file names are used so the FAT drive stays readable by
 * every Windows Setup build.
 */
object WinBoatProvisioner {

    const val GUEST_USER = "AndroWin"
    const val GUEST_PASSWORD = "androwin"
    const val AGENT_PORT = 7148
    const val INSTALL_MARKER = ".windows_installed"

    private const val DOLLAR = "%DOLLAR%"

    /** Replaces the marker token with a real PowerShell dollar sign. */
    private fun ps(text: String): String = text.replace(DOLLAR, "$")

    fun isWindowsInstalled(workDir: File): Boolean =
        File(workDir, INSTALL_MARKER).isFile

    fun markInstalled(workDir: File) {
        try {
            File(workDir, INSTALL_MARKER).writeText("installed=${System.currentTimeMillis()}\n")
        } catch (_: Throwable) {
            // A missing marker only means the ISO stays attached on the next boot.
        }
    }

    /**
     * Writes the OEM folder and returns it. The folder is attached read-only with
     * `-drive file=fat:ro:<dir>,if=none,id=oem0 -device usb-storage,drive=oem0`.
     */
    fun prepareOemFolder(workDir: File): File {
        val oemDir = File(workDir, "unattend_oem")
        oemDir.mkdirs()

        File(oemDir, "autounattend.xml").writeText(ps(AUTOUNATTEND))
        File(oemDir, "setup.ps1").writeText(ps(SETUP_PS1))
        File(oemDir, "agent.ps1").writeText(ps(AGENT_PS1))

        // Remove stale files that would confuse Windows Setup.
        oemDir.listFiles()?.forEach { file ->
            val keep = file.name.equals("autounattend.xml", true) ||
                file.name.equals("setup.ps1", true) ||
                file.name.equals("agent.ps1", true)
            if (!keep) file.delete()
        }
        return oemDir
    }

    // ---------------------------------------------------------------------
    // autounattend.xml
    // ---------------------------------------------------------------------
    private val AUTOUNATTEND = """
<?xml version="1.0" encoding="utf-8"?>
<unattend xmlns="urn:schemas-microsoft-com:unattend"
    xmlns:wcm="http://schemas.microsoft.com/WMIConfig/2002/State">

  <settings pass="windowsPE">
    <component name="Microsoft-Windows-International-Core-WinPE"
        processorArchitecture="arm64"
        publicKeyToken="31bf3856ad364e35"
        language="neutral"
        versionScope="nonSxS"
        xmlns:wcm="http://schemas.microsoft.com/WMIConfig/2002/State">
      <SetupUILanguage>
        <UILanguage>en-US</UILanguage>
      </SetupUILanguage>
      <InputLocale>en-US</InputLocale>
      <SystemLocale>en-US</SystemLocale>
      <UILanguage>en-US</UILanguage>
      <UserLocale>en-US</UserLocale>
    </component>

    <component name="Microsoft-Windows-Setup"
        processorArchitecture="arm64"
        publicKeyToken="31bf3856ad364e35"
        language="neutral"
        versionScope="nonSxS"
        xmlns:wcm="http://schemas.microsoft.com/WMIConfig/2002/State">

      <RunSynchronous>
        <RunSynchronousCommand wcm:action="add">
          <Order>1</Order>
          <Description>Bypass TPM check</Description>
          <Path>reg add HKLM\SYSTEM\Setup\LabConfig /v BypassTPMCheck /t REG_DWORD /d 1 /f</Path>
        </RunSynchronousCommand>
        <RunSynchronousCommand wcm:action="add">
          <Order>2</Order>
          <Description>Bypass Secure Boot check</Description>
          <Path>reg add HKLM\SYSTEM\Setup\LabConfig /v BypassSecureBootCheck /t REG_DWORD /d 1 /f</Path>
        </RunSynchronousCommand>
        <RunSynchronousCommand wcm:action="add">
          <Order>3</Order>
          <Description>Bypass RAM check</Description>
          <Path>reg add HKLM\SYSTEM\Setup\LabConfig /v BypassRAMCheck /t REG_DWORD /d 1 /f</Path>
        </RunSynchronousCommand>
        <RunSynchronousCommand wcm:action="add">
          <Order>4</Order>
          <Description>Bypass CPU check</Description>
          <Path>reg add HKLM\SYSTEM\Setup\LabConfig /v BypassCPUCheck /t REG_DWORD /d 1 /f</Path>
        </RunSynchronousCommand>
        <RunSynchronousCommand wcm:action="add">
          <Order>5</Order>
          <Description>Skip network requirement in OOBE</Description>
          <Path>reg add HKLM\SOFTWARE\Microsoft\Windows\CurrentVersion\OOBE /v BypassNRO /t REG_DWORD /d 1 /f</Path>
        </RunSynchronousCommand>
      </RunSynchronous>

      <DiskConfiguration>
        <Disk wcm:action="add">
          <DiskID>0</DiskID>
          <WillWipeDisk>true</WillWipeDisk>
          <CreatePartitions>
            <CreatePartition wcm:action="add">
              <Order>1</Order>
              <Type>EFI</Type>
              <Size>260</Size>
            </CreatePartition>
            <CreatePartition wcm:action="add">
              <Order>2</Order>
              <Type>MSR</Type>
              <Size>16</Size>
            </CreatePartition>
            <CreatePartition wcm:action="add">
              <Order>3</Order>
              <Type>Primary</Type>
              <Extend>true</Extend>
            </CreatePartition>
          </CreatePartitions>
          <ModifyPartitions>
            <ModifyPartition wcm:action="add">
              <Order>1</Order>
              <PartitionID>1</PartitionID>
              <Label>System</Label>
              <Format>FAT32</Format>
            </ModifyPartition>
            <ModifyPartition wcm:action="add">
              <Order>2</Order>
              <PartitionID>2</PartitionID>
            </ModifyPartition>
            <ModifyPartition wcm:action="add">
              <Order>3</Order>
              <PartitionID>3</PartitionID>
              <Label>Windows</Label>
              <Format>NTFS</Format>
              <Letter>C</Letter>
            </ModifyPartition>
          </ModifyPartitions>
        </Disk>
        <WillShowUI>OnError</WillShowUI>
      </DiskConfiguration>

      <ImageInstall>
        <OSImage>
          <InstallFrom>
            <MetaData wcm:action="add">
              <Key>/IMAGE/NAME</Key>
              <Value>Windows 11 Pro</Value>
            </MetaData>
          </InstallFrom>
          <InstallTo>
            <DiskID>0</DiskID>
            <PartitionID>3</PartitionID>
          </InstallTo>
          <InstallToAvailablePartition>false</InstallToAvailablePartition>
          <WillShowUI>OnError</WillShowUI>
        </OSImage>
      </ImageInstall>

      <UserData>
        <AcceptEula>true</AcceptEula>
        <FullName>AndroWin</FullName>
        <Organization>AndroWin</Organization>
        <ProductKey>
          <Key>VK7JG-NPHTM-C97JM-9MPGT-3V66T</Key>
          <WillShowUI>OnError</WillShowUI>
        </ProductKey>
      </UserData>
    </component>
  </settings>

  <settings pass="specialize">
    <component name="Microsoft-Windows-Shell-Setup"
        processorArchitecture="arm64"
        publicKeyToken="31bf3856ad364e35"
        language="neutral"
        versionScope="nonSxS"
        xmlns:wcm="http://schemas.microsoft.com/WMIConfig/2002/State">
      <ComputerName>ANDROWIN</ComputerName>
      <TimeZone>UTC</TimeZone>
    </component>
  </settings>

  <settings pass="oobeSystem">
    <component name="Microsoft-Windows-International-Core"
        processorArchitecture="arm64"
        publicKeyToken="31bf3856ad364e35"
        language="neutral"
        versionScope="nonSxS"
        xmlns:wcm="http://schemas.microsoft.com/WMIConfig/2002/State">
      <InputLocale>en-US</InputLocale>
      <SystemLocale>en-US</SystemLocale>
      <UILanguage>en-US</UILanguage>
      <UserLocale>en-US</UserLocale>
    </component>

    <component name="Microsoft-Windows-Shell-Setup"
        processorArchitecture="arm64"
        publicKeyToken="31bf3856ad364e35"
        language="neutral"
        versionScope="nonSxS"
        xmlns:wcm="http://schemas.microsoft.com/WMIConfig/2002/State">

      <OOBE>
        <HideEULAPage>true</HideEULAPage>
        <HideOnlineAccountScreens>true</HideOnlineAccountScreens>
        <HideWirelessSetupInOOBE>true</HideWirelessSetupInOOBE>
        <ProtectYourPC>3</ProtectYourPC>
        <NetworkLocation>Home</NetworkLocation>
      </OOBE>

      <UserAccounts>
        <LocalAccounts>
          <LocalAccount wcm:action="add">
            <Name>AndroWin</Name>
            <DisplayName>AndroWin</DisplayName>
            <Description>AndroWin local administrator</Description>
            <Group>Administrators</Group>
            <Password>
              <Value>androwin</Value>
              <PlainText>true</PlainText>
            </Password>
          </LocalAccount>
        </LocalAccounts>
      </UserAccounts>

      <AutoLogon>
        <Enabled>true</Enabled>
        <Username>AndroWin</Username>
        <Password>
          <Value>androwin</Value>
          <PlainText>true</PlainText>
        </Password>
        <LogonCount>3</LogonCount>
      </AutoLogon>

      <FirstLogonCommands>
        <SynchronousCommand wcm:action="add">
          <Order>1</Order>
          <Description>AndroWin guest setup</Description>
          <CommandLine>powershell.exe -NoProfile -ExecutionPolicy Bypass -Command "&amp; { %DOLLAR%drv = Get-PSDrive -PSProvider FileSystem | Where-Object { Test-Path (Join-Path %DOLLAR%_.Root 'setup.ps1') } | Select-Object -First 1; if (%DOLLAR%drv) { &amp; (Join-Path %DOLLAR%drv.Root 'setup.ps1') } }"</CommandLine>
          <RequiresUserInput>false</RequiresUserInput>
        </SynchronousCommand>
      </FirstLogonCommands>
    </component>
  </settings>
</unattend>
"""

    // ---------------------------------------------------------------------
    // setup.ps1  (runs once, on first logon, as the AndroWin administrator)
    // ---------------------------------------------------------------------
    private val SETUP_PS1 = """
# AndroWin guest configuration. Runs once on first logon.
%DOLLAR%%ErrorActionPreference = 'Continue'
%DOLLAR%log = 'C:\ProgramData\AndroWin'
if (-not (Test-Path %DOLLAR%log)) { New-Item -ItemType Directory -Path %DOLLAR%log -Force | Out-Null }
Start-Transcript -Path (Join-Path %DOLLAR%log 'setup.log') -Append -Force | Out-Null

# 1) Enable Remote Desktop and relax NLA for the local QEMU port forward.
Set-ItemProperty 'HKLM:\System\CurrentControlSet\Control\Terminal Server' -Name fDenyTSConnections -Value 0 -Type DWord
%DOLLAR%rdp = 'HKLM:\System\CurrentControlSet\Control\Terminal Server\WinStations\RDP-Tcp'
Set-ItemProperty %DOLLAR%rdp -Name UserAuthentication -Value 0 -Type DWord
Set-ItemProperty %DOLLAR%rdp -Name SecurityLayer -Value 0 -Type DWord
Set-ItemProperty %DOLLAR%rdp -Name MinEncryptionLevel -Value 1 -Type DWord

# 2) RemoteApp allow list (seamless single-window apps).
New-Item -Path 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\Terminal Server\TSAppAllowList' -Force | Out-Null
Set-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\Terminal Server\TSAppAllowList' -Name fDisabledAllowList -Value 1 -Type DWord

# 3) Firewall rules for RDP and the guest agent.
New-NetFirewallRule -DisplayName 'AndroWin RDP' -Direction Inbound -Protocol TCP -LocalPort 3389 -Action Allow -ErrorAction SilentlyContinue | Out-Null
New-NetFirewallRule -DisplayName 'AndroWin Agent' -Direction Inbound -Protocol TCP -LocalPort 7148 -Action Allow -ErrorAction SilentlyContinue | Out-Null

# 4) Allow the agent to bind http://+:7148/.
netsh http add urlacl url=http://+:7148/ user=Everyone | Out-Null

# 5) Install the guest agent.
Copy-Item -Path (Join-Path %DOLLAR%PSScriptRoot 'agent.ps1') -Destination (Join-Path %DOLLAR%log 'agent.ps1') -Force

# 6) Start the agent automatically at every boot.
%DOLLAR%action = New-ScheduledTaskAction -Execute 'powershell.exe' -Argument '-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File C:\ProgramData\AndroWin\agent.ps1'
%DOLLAR%trigger = New-ScheduledTaskTrigger -AtStartup
%DOLLAR%principal = New-ScheduledTaskPrincipal -UserId 'SYSTEM' -LogonType ServiceAccount -RunLevel Highest
Register-ScheduledTask -TaskName 'AndroWinAgent' -Action %DOLLAR%action -Trigger %DOLLAR%trigger -Principal %DOLLAR%principal -Force | Out-Null
Start-ScheduledTask -TaskName 'AndroWinAgent' -ErrorAction SilentlyContinue

# 7) Keep the virtual machine awake.
powercfg /change standby-timeout-ac 0 2>%DOLLAR%null
powercfg /change monitor-timeout-ac 0 2>%DOLLAR%null
powercfg /change hibernate-timeout-ac 0 2>%DOLLAR%null

# 8) Mark setup as done.
Set-Content -Path (Join-Path %DOLLAR%log 'setup.done') -Value 'ok'
Stop-Transcript
"""

    // ---------------------------------------------------------------------
    // agent.ps1  (SYSTEM scheduled task, listens on :7148)
    // ---------------------------------------------------------------------
    private val AGENT_PS1 = """
%DOLLAR%ErrorActionPreference = 'SilentlyContinue'

function Get-AndroWinApps {
    %DOLLAR%items = New-Object System.Collections.ArrayList
    %DOLLAR%shell = New-Object -ComObject WScript.Shell
    %DOLLAR%roots = @(
        (Join-Path %DOLLAR%env:ProgramData 'Microsoft\Windows\Start Menu\Programs'),
        (Join-Path %DOLLAR%env:APPDATA 'Microsoft\Windows\Start Menu\Programs')
    )
    foreach (%DOLLAR%root in %DOLLAR%roots) {
        if (-not (Test-Path %DOLLAR%root)) { continue }
        Get-ChildItem -Path %DOLLAR%root -Filter *.lnk -Recurse -ErrorAction SilentlyContinue | ForEach-Object {
            %DOLLAR%lnk = %DOLLAR%shell.CreateShortcut(%DOLLAR%_.FullName)
            %DOLLAR%target = %DOLLAR%lnk.TargetPath
            if (%DOLLAR%target -and (%DOLLAR%target.ToLower().EndsWith('.exe'))) {
                if (Test-Path %DOLLAR%target) {
                    [void]%DOLLAR%items.Add([pscustomobject]@{ name = %DOLLAR%_.BaseName; exe = %DOLLAR%target })
                }
            }
        }
    }
    %DOLLAR%seen = @{}
    %DOLLAR%out = @()
    foreach (%DOLLAR%item in %DOLLAR%items) {
        if (-not %DOLLAR%seen.ContainsKey(%DOLLAR%item.exe)) {
            %DOLLAR%seen[%DOLLAR%item.exe] = 1
            %DOLLAR%out += %DOLLAR%item
        }
    }
    return ,%DOLLAR%out
}

%DOLLAR%listener = New-Object System.Net.HttpListener
%DOLLAR%listener.Prefixes.Add('http://+:7148/')
while (%DOLLAR%true) {
    try {
        %DOLLAR%listener.Start()
        break
    } catch {
        Start-Sleep -Seconds 3
    }
}

while (%DOLLAR%true) {
    try {
        %DOLLAR%ctx = %DOLLAR%listener.GetContext()
    } catch {
        Start-Sleep -Seconds 1
        continue
    }
    %DOLLAR%res = %DOLLAR%ctx.Response
    %DOLLAR%path = %DOLLAR%ctx.Request.Url.AbsolutePath.ToLower()
    try {
        if (%DOLLAR%path -eq '/health') {
            %DOLLAR%body = '{"status":"ok"}'
        } elseif (%DOLLAR%path -eq '/apps') {
            %DOLLAR%apps = @(Get-AndroWinApps)
            if (%DOLLAR%apps.Count -eq 0) {
                %DOLLAR%body = '[]'
            } else {
                %DOLLAR%body = ConvertTo-Json -InputObject %DOLLAR%apps -Compress -Depth 4
                if (-not %DOLLAR%body) { %DOLLAR%body = '[]' }
            }
        } else {
            %DOLLAR%res.StatusCode = 404
            %DOLLAR%body = '{"error":"not found"}'
        }
        %DOLLAR%bytes = [System.Text.Encoding]::UTF8.GetBytes(%DOLLAR%body)
        %DOLLAR%res.ContentType = 'application/json; charset=utf-8'
        %DOLLAR%res.ContentLength64 = %DOLLAR%bytes.Length
        %DOLLAR%res.OutputStream.Write(%DOLLAR%bytes, 0, %DOLLAR%bytes.Length)
        %DOLLAR%res.OutputStream.Close()
    } catch {
        try { %DOLLAR%res.Abort() } catch { }
    }
}
"""
}
