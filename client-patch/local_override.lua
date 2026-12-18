-- Local account login UI & SDK override for offline preservation debugging.
-- Deployed to /sdcard/Android/data/com.sevendoc.mlxc.aligames/files/local_override.lua

local SDKConfigIns = luanet.import_type("SDKConfig").Ins

_G.OFFLINE_LOGIN_PARAM = _G.OFFLINE_LOGIN_PARAM or "OFFLINE"
_G.FUNCTION_ALL_OPEN = 0

local PREFS_LAST_ACCOUNT = "LOCAL_LOGIN_ACCOUNT_NAME"
local DEFAULT_ACCOUNT_NAME = ""
local LOCAL_LOGIN_MSG_ID = 1099

local hooksInstalled = false
local loggedIn = false
local loginBusy = false
local forwardedResp = false
local localLoginMode = false
local currentAccountId = nil
local currentAccountName = nil
local currentToken = "local_dev_token"
local pendingLoginResp = nil
local activeLoginPanel = nil
local activeRedemptionPanel = nil
local runtimeScope = nil

local uiState = {
    inputCtl = nil,
    titleGO = nil,
    placeholderGO = nil,
    statusGO = nil,
    closeBtnGO = nil,
}

local function trim(s)
    if s == nil then return "" end
    return tostring(s):match("^%s*(.-)%s*$") or ""
end

local function logInfo(fmt, ...)
    local ok, msg = pcall(string.format, fmt, ...)
    local text = ok and msg or tostring(fmt)
    print("[LOCAL_LOGIN] " .. text)
    if _G.Log and _G.Log.Log then
        pcall(_G.Log.Log, "[LOCAL_LOGIN] %s", text)
    end
end

local function showOsd(msg)
    if _G.Eventer and _G.Eventer.Fire then
        pcall(_G.Eventer.Fire, "ShowOSD", tostring(msg or ""))
    end
end

local function setStatusText(msg, isError)
    if uiState.statusGO ~= nil then
        pcall(_G.UGUIHelper.SetUGUIText, uiState.statusGO, tostring(msg or ""))
        pcall(function()
            local txtComp = _G.GameObject.GetComponent(uiState.statusGO, "Text")
            if txtComp ~= nil and _G.Color ~= nil then
                if isError then
                    txtComp.color = _G.Color(0.82, 0.14, 0.14, 1)
                else
                    txtComp.color = _G.Color(0.25, 0.25, 0.28, 1)
                end
            end
        end)
    end
end

local function getSavedAccountName()
    local saved = ""
    if _G.UGUIHelper and _G.UGUIHelper.GetPlayerPrefsString then
        local ok, val = pcall(_G.UGUIHelper.GetPlayerPrefsString, PREFS_LAST_ACCOUNT)
        if ok and val ~= nil then
            saved = trim(val)
        end
    end
    if saved == "" then
        saved = currentAccountName or DEFAULT_ACCOUNT_NAME
    end
    return saved
end

local function saveAccountName(name)
    if _G.UGUIHelper and _G.UGUIHelper.SetPlayerPrefsString then
        pcall(_G.UGUIHelper.SetPlayerPrefsString, PREFS_LAST_ACCOUNT, name)
    end
end

local function formatCurrentAccountSummary()
    if loggedIn and currentAccountId ~= nil then
        local showName = currentAccountName or currentAccountId
        if tostring(showName) == tostring(currentAccountId) then
            return string.format("当前账号：%s", tostring(currentAccountId))
        end
        return string.format("当前账号：%s (ID:%s)", tostring(showName), tostring(currentAccountId))
    end
    return "未登录，请点击账号登录"
end

local function refreshLoginPanelWidgets()
    local p = activeLoginPanel
    if p == nil or p.Controls == nil then return end

    if p.Controls.HintText then
        pcall(function()
            if p.Controls.HintText.SetVisible then
                p.Controls.HintText:SetVisible(true)
            end
            if p.Controls.HintText.SetLabel then
                p.Controls.HintText:SetLabel(formatCurrentAccountSummary())
            end
        end)
    end

    if loggedIn then
        if p.Controls.LoginButton and p.Controls.LoginButton.SetVisible then
            pcall(function() p.Controls.LoginButton:SetVisible(true) end)
        end
        if p.Controls.SDKLoginButton and p.Controls.SDKLoginButton.SetVisible then
            pcall(function() p.Controls.SDKLoginButton:SetVisible(false) end)
        end
        if p.Controls.LogoutBtn then
            pcall(function()
                if p.Controls.LogoutBtn.SetVisible then
                    p.Controls.LogoutBtn:SetVisible(true)
                end
                if p.Controls.LogoutBtn.SetButtonText then
                    p.Controls.LogoutBtn:SetButtonText("切换账号")
                end
            end)
        end
    else
        if p.Controls.LoginButton and p.Controls.LoginButton.SetVisible then
            pcall(function() p.Controls.LoginButton:SetVisible(false) end)
        end
        if p.Controls.SDKLoginButton then
            pcall(function()
                if p.Controls.SDKLoginButton.SetVisible then
                    p.Controls.SDKLoginButton:SetVisible(true)
                end
                if p.Controls.SDKLoginButton.SetButtonText then
                    p.Controls.SDKLoginButton:SetButtonText("账号登录")
                end
            end)
        end
        if p.Controls.LogoutBtn and p.Controls.LogoutBtn.SetVisible then
            pcall(function() p.Controls.LogoutBtn:SetVisible(false) end)
        end
    end
end

local function setDialogBtnText(btnGO, text)
    if btnGO == nil then return end
    local lblGO = _G.GameObjectHelper.FindChildByName(btnGO, "SaveDesc")
    if lblGO ~= nil then
        pcall(_G.UGUIHelper.SetUGUIText, lblGO, text)
    end
end

local function configureLoginPopup(panel)
    if panel == nil or panel.gameObject == nil or panel.Controls == nil then return end
    activeRedemptionPanel = panel
    local rootGO = panel.gameObject

    if panel.Controls.Bg and panel.Controls.Bg.SetVisible then
        pcall(function() panel.Controls.Bg:SetVisible(false) end)
    end

    uiState.inputCtl = panel.Controls.InputRedemptionCode
    if uiState.inputCtl ~= nil and uiState.inputCtl.SetInputValue then
        pcall(function() uiState.inputCtl:SetInputValue(getSavedAccountName()) end)
    end

    uiState.titleGO = _G.GameObjectHelper.FindChildByName(rootGO, "TopTitleDesc")
    if uiState.titleGO ~= nil then
        pcall(_G.UGUIHelper.SetUGUIText, uiState.titleGO, "账号登录")
    end

    uiState.statusGO = _G.GameObjectHelper.FindChildByName(rootGO, "popLabel")

    local inputGO = panel.Controls.InputRedemptionCode and panel.Controls.InputRedemptionCode.gameObject or nil
    if inputGO ~= nil then
        local ph = _G.GameObjectHelper.FindChildByName(inputGO, "Placeholder")
        if ph ~= nil then
            uiState.placeholderGO = ph
            pcall(_G.UGUIHelper.SetUGUIText, ph, "请输入账号名（中英文/数字/_/-/.）")
        end
    end

    local ensureBtnGO = panel.Controls.EnsureButton and panel.Controls.EnsureButton.gameObject or nil
    local cancelBtnGO = panel.Controls.CancelButton and panel.Controls.CancelButton.gameObject or nil
    setDialogBtnText(ensureBtnGO, "登录")
    setDialogBtnText(cancelBtnGO, "创建并登录")

    if cancelBtnGO ~= nil and uiState.closeBtnGO == nil then
        local okClose, closeGO = pcall(_G.UnityEngine.GameObject.Instantiate, cancelBtnGO, cancelBtnGO.transform.parent)
        if okClose and closeGO ~= nil then
            _G.GameObjectHelper.SetGameObjectName(closeGO, "LocalLoginCloseBtn")
            uiState.closeBtnGO = closeGO
            setDialogBtnText(closeGO, "返回")
            pcall(function()
                _G.UGUIHelper.SetUGUIRectSizeData(closeGO, 110, 48)
                _G.UGUIHelper.SetUGUIRecetPos(closeGO, 210, 390, 0)
            end)
            if _G.BindButtonClickEvent then
                pcall(_G.BindButtonClickEvent, closeGO, panel.name or "UIPanelRedemptionCode", function()
                    if loggedIn and activeRedemptionPanel ~= nil then
                        activeRedemptionPanel:DestroyPanel()
                    end
                end)
            end
        end
    end
    if uiState.closeBtnGO ~= nil then
        pcall(_G.GameObjectHelper.SetActive, uiState.closeBtnGO, loggedIn and true or false)
    end

    setStatusText(loggedIn and formatCurrentAccountSummary() or "请输入账号名登录，或点击创建新账号。", false)
    logInfo("Configured native UIPanelRedemptionCode for local login (loggedIn=%s)", tostring(loggedIn))
end

local function closeLoginPopup()
    localLoginMode = false
    if activeRedemptionPanel ~= nil then
        local p = activeRedemptionPanel
        activeRedemptionPanel = nil
        pcall(function() p:DestroyPanel() end)
    elseif _G.UIPanelManagerIns and _G.UIPanelManagerIns:PanelIsOpen("UIPanelRedemptionCode") then
        pcall(_G.Eventer.Fire, "UIDestroyPanel", "UIPanelRedemptionCode")
    end
end

local function openLoginPopupNow(forceOpen)
    if not forceOpen and loggedIn then
        return
    end
    if not _G.UIPanelManagerIns or not _G.UIPanelManagerIns.panels then return end
    local cls = _G.UIPanelManagerIns.panels.UIPanelRedemptionCode
    if cls == nil then
        logInfo("UIPanelRedemptionCode panel not found")
        return
    end

    localLoginMode = true
    cls.procedureScope = { "login", "lobby" }
    cls.show3DModel = false

    if _G.UIPanelManagerIns:PanelIsOpen("UIPanelRedemptionCode") and activeRedemptionPanel ~= nil then
        configureLoginPopup(activeRedemptionPanel)
        return
    end

    logInfo("Opening UIPanelRedemptionCode as local login dialog (force=%s)", tostring(forceOpen))
    pcall(_G.Eventer.Fire, "UIOpenPanel", "UIPanelRedemptionCode")
end

local function showLoginBox(forceOpen)
    if not forceOpen and loggedIn then
        refreshLoginPanelWidgets()
        return
    end
    if runtimeScope ~= nil and runtimeScope.SetTimer ~= nil then
        runtimeScope:SetTimer(1, 0.05, function()
            openLoginPopupNow(forceOpen)
        end)
    else
        openLoginPopupNow(forceOpen)
    end
end

local function getLoginServerInfo()
    local loginUrl = ""
    if _G.HttpHelper and _G.HttpHelper.GetLoginServerURL then
        local ok, u = pcall(_G.HttpHelper.GetLoginServerURL)
        if ok and u ~= nil then
            loginUrl = trim(u)
        end
    end
    loginUrl = loginUrl:gsub("/+$", "")
    if loginUrl == "" then
        loginUrl = "http://127.0.0.1:17810"
    end
    local host = loginUrl:match("^%a+://([^/:]+)")
    if host == nil or host == "" then
        host = "127.0.0.1"
    end
    return loginUrl, host
end

local function submitAccountLogin(createAccount)
    logInfo("Button clicked submitAccountLogin(create=%s)", tostring(createAccount))
    if loginBusy then
        showOsd("正在登录中，请稍候...")
        return
    end
    local accountName = ""
    if uiState.inputCtl ~= nil and uiState.inputCtl.GetInputValue then
        accountName = trim(uiState.inputCtl:GetInputValue())
    end
    if accountName == "" then
        local msg = "请输入账号名"
        setStatusText(msg, true)
        showOsd(msg)
        return
    end

    local loginUrl, serverHost = getLoginServerInfo()

    loginBusy = true
    setStatusText(createAccount and "正在创建并登录..." or "正在登录...", false)
    logInfo("Submitting %s accountName=%s url=%s/local/login",
        createAccount and "CREATE" or "LOGIN", accountName, loginUrl)

    local ok, sent = pcall(_G.SendProcedureJsonMsg, LOCAL_LOGIN_MSG_ID, {
        AccountName = accountName,
        CreateAccount = createAccount and true or false,
    }, loginUrl)

    if not ok or sent == false then
        loginBusy = false
        local errMsg = "发送登录请求失败，请检查服务端连接"
        setStatusText(errMsg, true)
        showOsd(errMsg)
        logInfo("SendProcedureJsonMsg failed ok=%s sent=%s", tostring(ok), tostring(sent))
    end
end

local function onLocalLoginResponse(isFail, resp)
    loginBusy = false
    if isFail == true or type(resp) ~= "table" then
        local msg = "连接本地登录服务失败，请确认服务端已启动"
        setStatusText(msg, true)
        showOsd(msg)
        logInfo("HTTP /local/login transport failed")
        return
    end

    local retCode = tonumber(resp.RetCode or -1) or -1
    if retCode ~= 0 then
        local msg = tostring(resp.Message or resp.RetMsg or ("登录失败 (" .. tostring(retCode) .. ")"))
        setStatusText(msg, true)
        showOsd(msg)
        logInfo("Login rejected code=%s msg=%s", tostring(retCode), msg)
        return
    end

    currentAccountId = tostring(resp.AccountID or "")
    currentAccountName = trim(resp.AccountName)
    if currentAccountName == "" then
        currentAccountName = currentAccountId
    end
    currentToken = tostring(resp.Token or "local_dev_token")
    loggedIn = true
    pendingLoginResp = resp
    forwardedResp = true

    saveAccountName(currentAccountName)
    closeLoginPopup()
    refreshLoginPanelWidgets()

    logInfo("Login succeeded accountId=%s accountName=%s newbie=%s",
        currentAccountId, currentAccountName, tostring(resp.Newbie))

    if _G.Eventer and _G.Eventer.Fire then
        pcall(_G.Eventer.Fire, "LoginToServerReceive", resp)
    end
    refreshLoginPanelWidgets()
end

local function resetLoginSession(openDialog)
    loggedIn = false
    loginBusy = false
    forwardedResp = false
    pendingLoginResp = nil
    currentAccountId = nil
    if _G.Eventer and _G.Eventer.Fire then
        pcall(_G.Eventer.Fire, "SDKUserLogin")
    end
    refreshLoginPanelWidgets()
    if openDialog then
        showLoginBox(true)
    end
end

local function registerLocalLoginMessage()
    _G.JsonNetMetaDefine({
        MessageName = "LocalLoginToServerJsonMessage",
        MessageApi = "local/login",
        MessageID = LOCAL_LOGIN_MSG_ID,
    })
    Receive = function(isErr, resp)
        onLocalLoginResponse(isErr, resp)
    end
end

local function wrapSendCommands()
    local origSendProc = _G.SendProcedureJsonMsg
    if type(origSendProc) == "function" then
        _G.SendProcedureJsonMsg = function(msgId, msg, url, ...)
            local nId = tonumber(msgId)
            if nId ~= nil and nId ~= LOCAL_LOGIN_MSG_ID and nId >= 1001 and nId <= 1006
                and loggedIn and pendingLoginResp ~= nil then
                if not forwardedResp and _G.Eventer and _G.Eventer.Fire then
                    forwardedResp = true
                    _G.Eventer.Fire("LoginToServerReceive", pendingLoginResp)
                end
                return
            end
            return origSendProc(msgId, msg, url, ...)
        end
    end

    local cmdNames = {
        "CMDSendAndroidHJLogin2ToServerJsonMessage",
        "CMDSendAndroidHJLoginToServerJsonMessage",
        "CMDSendDevelopMayDayToServerJsonMessage",
        "CMDSendAndroidJuFengLoginToServerJsonMessage",
        "CMDSendMAYDAY_ToServerJsonMessage",
    }
    for _, fnName in ipairs(cmdNames) do
        local orig = _G[fnName]
        if type(orig) == "function" then
            _G[fnName] = function(...)
                if loggedIn and pendingLoginResp ~= nil then
                    if not forwardedResp and _G.Eventer and _G.Eventer.Fire then
                        forwardedResp = true
                        _G.Eventer.Fire("LoginToServerReceive", pendingLoginResp)
                    end
                    return true
                end
                showLoginBox(false)
                return false
            end
        end
    end
end

local function wrapRedemptionPanel()
    if not _G.UIPanelManagerIns or not _G.UIPanelManagerIns.panels then return end
    local cls = _G.UIPanelManagerIns.panels.UIPanelRedemptionCode
    if cls == nil then
        logInfo("UIPanelRedemptionCode class not found")
        return
    end

    cls.procedureScope = { "login", "lobby" }

    if cls.Windows and cls.Windows.CancelButton and cls.Windows.CancelButton.Events then
        cls.Windows.CancelButton.Events.ButtonClick = "OnCreateAccountBtnClick"
    end

    local origOnOpen = cls.OnOpen
    cls.OnOpen = function(self, ...)
        if localLoginMode then
            configureLoginPopup(self)
            return
        end
        self.show3DModel = true
        if origOnOpen then return origOnOpen(self, ...) end
    end

    local origOnClose = cls.OnClose
    cls.OnClose = function(self, ...)
        activeRedemptionPanel = nil
        uiState.inputCtl = nil
        uiState.titleGO = nil
        uiState.placeholderGO = nil
        uiState.statusGO = nil
        uiState.closeBtnGO = nil
        cls.show3DModel = true
        local wasLogin = localLoginMode
        localLoginMode = false
        if not wasLogin and origOnClose then
            return origOnClose(self, ...)
        end
    end

    local origOnEnsure = cls.OnEnsureBtnClick
    cls.OnEnsureBtnClick = function(self, ...)
        if localLoginMode then
            submitAccountLogin(false)
            return
        end
        if origOnEnsure then return origOnEnsure(self, ...) end
    end

    local origOnCloseBtn = cls.OnCloseBtnClick
    cls.OnCreateAccountBtnClick = function(self, ...)
        if localLoginMode then
            submitAccountLogin(true)
            return
        end
        if origOnCloseBtn then return origOnCloseBtn(self, ...) end
    end

    cls.OnCloseBtnClick = function(self, ...)
        if localLoginMode then
            if loggedIn then
                self:DestroyPanel()
            end
            return
        end
        if origOnCloseBtn then return origOnCloseBtn(self, ...) end
    end
end

local function wrapLoginPanel()
    if not _G.UIPanelManagerIns or not _G.UIPanelManagerIns.panels then return end
    local cls = _G.UIPanelManagerIns.panels.UIPanelLoginJoinServer
    if cls == nil then
        logInfo("UIPanelLoginJoinServer class not found yet")
        return
    end

    local origOnOpen = cls.OnOpen
    cls.OnOpen = function(self, ...)
        activeLoginPanel = self
        if origOnOpen then origOnOpen(self, ...) end
        refreshLoginPanelWidgets()
        if not loggedIn then
            showLoginBox(true)
        end
    end

    local origOnClose = cls.OnClose
    cls.OnClose = function(self, ...)
        if activeLoginPanel == self then
            activeLoginPanel = nil
        end
        closeLoginPopup()
        if origOnClose then origOnClose(self, ...) end
    end

    cls.SDKReLogin = function(self, ...)
        activeLoginPanel = self
        logInfo("SDKReLogin clicked")
        showLoginBox(true)
    end

    cls.OnLogoutBtnClick = function(self, ...)
        activeLoginPanel = self
        logInfo("OnLogoutBtnClick clicked")
        resetLoginSession(true)
    end

    local origClickLobbyLogin = cls.ClickLobbyLogin
    cls.ClickLobbyLogin = function(self, ...)
        activeLoginPanel = self
        if origClickLobbyLogin then origClickLobbyLogin(self, ...) end
        refreshLoginPanelWidgets()
    end

    local origClearState = cls.ClearSdkLoginStateUI
    cls.ClearSdkLoginStateUI = function(self, ...)
        activeLoginPanel = self
        if origClearState then origClearState(self, ...) end
        refreshLoginPanelWidgets()
    end

    local origOnSDKLoginFinish = cls.OnSDKLoginFinish
    cls.OnSDKLoginFinish = function(self, ...)
        activeLoginPanel = self
        if origOnSDKLoginFinish then origOnSDKLoginFinish(self, ...) end
        refreshLoginPanelWidgets()
    end
end

local function ensureHooks()
    if hooksInstalled then return end
    if not _G.JsonNetMetaDefine or not _G.UIPanelManagerIns or not _G.Scope then
        return
    end
    hooksInstalled = true

    if _G.JsonPackDefine then
        _G.JsonPackDefine.LocalLoginToServerJsonMessage = LOCAL_LOGIN_MSG_ID
    end
    registerLocalLoginMessage()
    wrapSendCommands()
    wrapRedemptionPanel()
    wrapLoginPanel()

    local sc = _G.Scope.Create("globe.local_override_runtime")
    runtimeScope = sc
    if sc ~= nil then
        sc:SetTimer(-1, 0.5, function()
            if _G.FunctionUnlockMgrIns then
                _G.FunctionUnlockMgrIns.DebugTest_UnlockAllFuntionTypes = false
            end
            if _G.AccountDataMgr then
                local curUid = _G.AccountDataMgr:GetCurrentShowNekoUid()
                if curUid == nil or curUid == 0 then
                    local masterUid = _G.ActorMgrIns and _G.ActorMgrIns:GetMasterNekomm() or 0
                    if masterUid ~= nil and masterUid > 0 then
                        pcall(function() _G.AccountDataMgr:SetCurrentShowNekoUid(masterUid) end)
                    end
                end
            end
        end)
    else
        logInfo("WARNING: Scope.Create('globe.local_override_runtime') returned nil")
    end

    logInfo("Local login hooks installed")
end

-- Run ensureHooks right after Boot loads all Lua scripts and before ChangeProcedure("Login")
-- Note: BaseHelper.StopStopWatch is bound via LuaInterface as userdata, not Lua function.
if _G.Profiler and _G.Profiler.StopStopWatch ~= nil then
    local origStopStopWatch = _G.Profiler.StopStopWatch
    _G.Profiler.StopStopWatch = function(tag, ...)
        if tag == "LuaScriptLoaded" then
            local ok, err = pcall(ensureHooks)
            if not ok then
                logInfo("ensureHooks failed: %s", tostring(err))
            end
        end
        return origStopStopWatch(tag, ...)
    end
end

SDKManager.IsSDKReady = function()
    ensureHooks()
    return true
end

SDKManager.IsSessionVaild = function()
    ensureHooks()
    return loggedIn
end

SDKManager.GetLoginToken = function(refresh)
    ensureHooks()
    if not loggedIn or currentAccountId == nil then
        return _G.OFFLINE_LOGIN_PARAM or "OFFLINE"
    end
    return string.format("aligame615|||%s|||%s|||%s|||aligame|||1.13.6.0|||0",
        tostring(currentAccountId), tostring(currentToken), tostring(currentAccountId))
end
SDKManager.GetToken = SDKManager.GetLoginToken

SDKManager.ShowLogin = function()
    ensureHooks()
    showLoginBox(not loggedIn)
end

SDKManager.Logout = function()
    ensureHooks()
    resetLoginSession(true)
end

SDKManager.SDKSendMsgToServer = function(msgId, url, data)
    ensureHooks()
    local u = tostring(url or "")
    local msgStr = tostring(msgId or "")
    if string.find(u, "gameuser/login", 1, true) then
        local _, serverHost = getLoginServerInfo()
        local resp = {
            RetCode = 0,
            AccountID = currentAccountId or "100001",
            AccountName = currentAccountName or (currentAccountId or "100001"),
            Token = currentToken or "local_dev_token",
            LobbyAddr = serverHost or "127.0.0.1",
            LobbyPort = (pendingLoginResp and tonumber(pendingLoginResp.LobbyPort)) or 18080,
            Newbie = pendingLoginResp and pendingLoginResp.Newbie or false,
        }
        return true, tostring(msgId), _G.json and _G.json.encode(resp) or "{}"
    end
    if SDKConfigIns ~= nil then
        local ok, res = pcall(function()
            return SDKConfigIns:SDKSendMsgToServer(msgId, url, data)
        end)
        logInfo("SDKConfigIns:SDKSendMsgToServer id=%s url=%s ok=%s res=%s", msgStr, u, tostring(ok), tostring(res))
        if ok then
            return res ~= false
        end
    end
    logInfo("SDKSendMsgToServer unavailable id=%s url=%s data=%s", msgStr, u, tostring(data))
    return false
end
