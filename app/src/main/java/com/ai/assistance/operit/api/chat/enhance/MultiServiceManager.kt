package com.ai.assistance.operit.api.chat.enhance

import android.content.Context
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.api.chat.llmprovider.AIService
import com.ai.assistance.operit.api.chat.llmprovider.AIServiceFactory
import com.ai.assistance.operit.api.chat.llmprovider.VoiceNoteInput
import com.ai.assistance.operit.api.chat.llmprovider.VoiceNoteRoute
import com.ai.assistance.operit.api.chat.llmprovider.RateLimitedAIService
import com.ai.assistance.operit.api.chat.llmprovider.RateLimiterRegistry
import com.ai.assistance.operit.api.chat.llmprovider.RequestConcurrencyRegistry
import com.ai.assistance.operit.data.model.FunctionType
import com.ai.assistance.operit.data.model.ModelConfigData
import com.ai.assistance.operit.data.model.ModelParameter
import com.ai.assistance.operit.data.model.getModelByIndex
import com.ai.assistance.operit.data.model.getValidModelIndex
import com.ai.assistance.operit.data.preferences.FunctionalConfigManager
import com.ai.assistance.operit.data.preferences.ModelConfigManager
import kotlinx.coroutines.flow.first
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.model.getModelList
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/** 管理多个AIService实例，根据功能类型提供不同的服务配置 */
class MultiServiceManager(private val context: Context) {
    companion object {
        private const val TAG = "MultiServiceManager"
    }

    class ServiceLease internal constructor(
        private val closeAction: suspend () -> Unit,
        val service: AIService,
        val modelConfig: ModelConfigData,
        val modelParameters: List<ModelParameter<*>>
    ) {
        private val closed = AtomicBoolean(false)

        suspend fun close() {
            if (closed.compareAndSet(false, true)) {
                closeAction()
            }
        }
    }

    private class ManagedService(
        val service: AIService,
        val modelConfig: ModelConfigData,
        val accountSession: String? = null,
        var activeLeases: Int = 0,
        var retired: Boolean = false,
        var released: Boolean = false
    )

    private data class ServiceKey(
        val assistantId: String,
        val function: FunctionType,
        val configId: String,
        val modelIndex: Int
    )

    // 配置管理器
    private val functionalConfigManager = FunctionalConfigManager(context)
    private val modelConfigManager = ModelConfigManager(context)

    // 服务实例缓存
    private val serviceInstances = mutableMapOf<FunctionType, ManagedService>()
    private val customServiceInstances = mutableMapOf<ServiceKey, ManagedService>()
    private val retiredServices = mutableSetOf<ManagedService>()
    private val serviceMutex = Mutex()

    private val initMutex = Mutex()
    @Volatile private var isInitialized = false

    // 默认AIService，用于兼容现有代码
    private var defaultService: ManagedService? = null

    /** 初始化服务管理器，确保配置已经准备好 */
    suspend fun initialize() {
        ensureInitialized()
    }

    private suspend fun ensureInitialized() {
        if (isInitialized) return
        initMutex.withLock {
            if (isInitialized) return
            isInitialized = true
        }
    }

    /** 获取指定功能类型的AIService */
    suspend fun getServiceForFunction(functionType: FunctionType): AIService {
        ensureInitialized()
        // MemoryLibrary takes a non-owning service, just like other legacy callers.
        if (functionType == FunctionType.MEMORY) acquireRoute(RouteUse.MEMORY, leased = false)?.let { return it.service }
        return serviceMutex.withLock {
            getOrCreateServiceForFunctionLocked(functionType).service
        }
    }

    /** 根据配置ID和模型索引获取AIService（不会修改功能映射） */
    suspend fun getServiceForConfig(configId: String, modelIndex: Int): AIService {
        ensureInitialized()
        return serviceMutex.withLock {
            getOrCreateServiceForConfigLocked(configId, modelIndex).service
        }
    }

    suspend fun acquireServiceForFunction(functionType: FunctionType): ServiceLease {
        ensureInitialized()
        val managedService =
            serviceMutex.withLock {
                getOrCreateServiceForFunctionLocked(functionType).also { it.activeLeases += 1 }
            }
        val modelParameters =
            modelConfigManager.getModelParametersForConfig(managedService.modelConfig.id)
        return ServiceLease(
            closeAction = { releaseLease(managedService) },
            service = managedService.service,
            modelConfig = managedService.modelConfig,
            modelParameters = modelParameters
        )
    }

    suspend fun acquireServiceForConfig(configId: String, modelIndex: Int): ServiceLease {
        ensureInitialized()
        val managedService =
            serviceMutex.withLock {
                getOrCreateServiceForConfigLocked(configId, modelIndex).also { it.activeLeases += 1 }
            }
        val modelParameters =
            modelConfigManager.getModelParametersForConfig(managedService.modelConfig.id)
        return ServiceLease(
            closeAction = { releaseLease(managedService) },
            service = managedService.service,
            modelConfig = managedService.modelConfig,
            modelParameters = modelParameters
        )
    }

    internal suspend fun acquireRoute(
        use: RouteUse, leased: Boolean = true, voice: VoiceNoteRoute? = null
    ): ServiceLease? {
        val owner = AssistantScope.currentId(context)
        check((use == RouteUse.VOICE) == (voice != null))
        if (voice != null) check(voice.owner == owner && voice.targets.isNotEmpty()) { "原声所属助手已变化，未发送录音" }
        val routes = ModelRoutes(context, owner)
        val order = voice?.targets ?: routes.order(use)
        if (order.isEmpty()) return null

        suspend fun open(target: RouteTarget): ServiceLease? = withContext(AssistantScope.executionContext(owner)) {
            val config = modelConfigManager.getModelConfig(target.configId) ?: return@withContext null
            val index = getModelList(config.modelName).indexOf(target.model)
            if (index < 0 || (voice != null && !VoiceNoteInput.available(config))) return@withContext null
            val handle = if (leased) acquireServiceForConfig(config.id, index) else ServiceLease(
                {}, getServiceForConfig(config.id, index), config, modelConfigManager.getModelParametersForConfig(config.id)
            )
            // A configuration edit between the two reads must never select model zero.
            if (getModelList(handle.modelConfig.modelName).getOrNull(index) == target.model &&
                (voice == null || VoiceNoteInput.available(handle.modelConfig))) handle
            else {
                handle.close()
                null
            }
        }

        // Unrouted recordings retain the original single service and its request policy.
        if (voice != null && !voice.ordered) return checkNotNull(open(order.single())) {
            "音频配置已变更，请在「${VoiceNoteInput.ROUTE_PATH}」重新选择模型"
        }
        for (target in order) {
            if (routes.until(target) > System.currentTimeMillis()) continue
            val first = open(target) ?: continue
            val routed = OrderedModelService(use, routes, order, target, first, ::open)
            return ServiceLease({ withContext(NonCancellable) { routed.closeAll() } },
                routed, first.modelConfig, first.modelParameters)
        }
        throw RoutesExhausted(routes.earliest(order), null)
    }

    private suspend fun getOrCreateServiceForFunctionLocked(functionType: FunctionType): ManagedService {
        val mapping = functionalConfigManager.getConfigMappingForFunction(functionType)
        return getOrCreateServiceForConfigLocked(mapping.configId, mapping.modelIndex, functionType)
    }

    private suspend fun getOrCreateServiceForConfigLocked(
        configId: String,
        modelIndex: Int,
        functionType: FunctionType = FunctionType.CHAT
    ): ManagedService {
        val normalizedIndex = modelIndex.coerceAtLeast(0)
        val actor = com.ai.assistance.operit.data.preferences.AssistantScope.currentId(context)
        val cacheKey = ServiceKey(actor, functionType, configId, normalizedIndex)
        val config = modelConfigManager.getModelConfigFlow(configId).first()
        val accountSession = when {
            config.subscriptionChannel.isNotEmpty() -> com.ai.assistance.operit.data.api.SubscriptionAccounts.get(context).sessionId(config.subscriptionChannel)
            config.apiProviderType == com.ai.assistance.operit.data.model.ApiProviderType.OPENAI_CODEX ->
                com.ai.assistance.operit.data.api.CodexAuthManager.getInstance(context).authState.value?.sessionId
            else -> null
        }
        customServiceInstances[cacheKey]?.let {
            if (it.modelConfig == config && it.accountSession == accountSession) return it
            // Existing leases keep their original identity; the next request gets the new
            // account. Never swap credentials underneath a tool continuation.
            customServiceInstances.remove(cacheKey)
            retireManagedServiceLocked(it)
        }
        val service = createServiceFromConfig(config, normalizedIndex)
        val managedService = ManagedService(
            service = service,
            modelConfig = config,
            accountSession = accountSession
        )
        customServiceInstances[cacheKey] = managedService

        AppLogger.d(TAG, "已为自定义配置创建服务实例，配置=$configId，模型索引=$normalizedIndex")
        return managedService
    }

    /** 获取默认服务（通常是CHAT功能的服务） */
    suspend fun getDefaultService(): AIService {
        ensureInitialized()
        return serviceMutex.withLock {
            (defaultService ?: getOrCreateServiceForFunctionLocked(FunctionType.CHAT)).service
        }
    }

    suspend fun cancelAllStreaming() {
        serviceMutex.withLock {
            val services = mutableSetOf<AIService>()
            services.addAll(serviceInstances.values.map { it.service })
            services.addAll(customServiceInstances.values.map { it.service })
            services.addAll(retiredServices.map { it.service })
            defaultService?.let { services.add(it.service) }

            services.forEach { service ->
                try {
                    service.cancelStreaming()
                } catch (e: Exception) {
                    AppLogger.e(TAG, "取消服务流式传输时出错", e)
                }
            }
        }
    }

    suspend fun resetAllTokenCounters() {
        serviceMutex.withLock {
            val services = mutableSetOf<AIService>()
            services.addAll(serviceInstances.values.map { it.service })
            services.addAll(customServiceInstances.values.map { it.service })
            services.addAll(retiredServices.map { it.service })
            defaultService?.let { services.add(it.service) }

            services.forEach { service ->
                try {
                    service.resetTokenCounts()
                } catch (e: Exception) {
                    AppLogger.e(TAG, "重置服务token计数器时出错", e)
                }
            }
        }
    }

    suspend fun resetTokenCountersForFunction(functionType: FunctionType) {
        val service = getServiceForFunction(functionType)
        try {
            service.resetTokenCounts()
        } catch (e: Exception) {
            AppLogger.e(TAG, "重置功能${functionType}的token计数器时出错", e)
        }
    }

    /** 刷新指定功能类型的服务实例 当配置更改时调用此方法 */
    suspend fun refreshServiceForFunction(functionType: FunctionType) {
        ensureInitialized()
        serviceMutex.withLock {
            serviceInstances.remove(functionType)?.let { retireManagedServiceLocked(it) }

            if (functionType == FunctionType.CHAT) {
                defaultService = null
                val customServices = customServiceInstances.values.toList()
                customServiceInstances.clear()
                customServices.forEach { service ->
                    retireManagedServiceLocked(service)
                }
            } else {
                val keys = customServiceInstances.keys.filter { it.function == functionType }
                keys.forEach { key ->
                    customServiceInstances.remove(key)?.let { retireManagedServiceLocked(it) }
                }
            }

            AppLogger.d(TAG, "已移除功能${functionType}的服务实例缓存")
        }
    }

    /** 刷新所有服务实例 当全局设置更改时调用此方法 */
    suspend fun refreshAllServices() {
        ensureInitialized()
        serviceMutex.withLock {
            val services = mutableSetOf<ManagedService>()
            services.addAll(serviceInstances.values)
            services.addAll(customServiceInstances.values)
            services.addAll(retiredServices)
            defaultService?.let { services.add(it) }

            serviceInstances.clear()
            customServiceInstances.clear()
            retiredServices.clear()
            defaultService = null
            services.forEach { service ->
                closeManagedServiceLocked(service, cancelStreaming = true)
            }
            AppLogger.d(TAG, "已清除所有服务实例缓存并释放资源")
        }
    }

    private suspend fun releaseLease(managedService: ManagedService) {
        serviceMutex.withLock {
            managedService.activeLeases = (managedService.activeLeases - 1).coerceAtLeast(0)
            closeRetiredServiceLocked(managedService)
        }
    }

    private fun retireManagedServiceLocked(managedService: ManagedService) {
        managedService.retired = true
        retiredServices.add(managedService)
        closeRetiredServiceLocked(managedService)
    }

    private fun closeRetiredServiceLocked(managedService: ManagedService) {
        if (managedService.retired && managedService.activeLeases == 0) {
            closeManagedServiceLocked(managedService, cancelStreaming = false)
        }
    }

    private fun closeManagedServiceLocked(managedService: ManagedService, cancelStreaming: Boolean) {
        if (managedService.released) {
            return
        }
        managedService.released = true
        retiredServices.remove(managedService)
        try {
            if (cancelStreaming) {
                managedService.service.cancelStreaming()
            }
            managedService.service.release()
            AppLogger.d(TAG, "已释放服务资源: providerModel=${managedService.service.providerModel}")
        } catch (e: Exception) {
            AppLogger.e(TAG, "释放服务资源时出错", e)
        }
    }

    /** 根据配置创建AIService实例 */
    private suspend fun createServiceFromConfig(config: ModelConfigData, modelIndex: Int): AIService {
        // 使用公共函数计算有效索引
        val actualIndex = getValidModelIndex(config.modelName, modelIndex)
        
        // 记录越界警告
        if (actualIndex != modelIndex && modelIndex != 0) {
            val modelList = config.modelName.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            AppLogger.w(TAG, "模型索引 $modelIndex 超出范围(0-${modelList.size - 1})，自动使用第一个模型")
        }
        
        // 根据实际索引选择具体模型
        val selectedModelName = getModelByIndex(config.modelName, actualIndex)
        
        // 创建一个临时配置，使用选中的模型名称
        val configWithSelectedModel = config.copy(modelName = selectedModelName)
        
        AppLogger.d(TAG, "创建服务: 原始模型='${config.modelName}', 选中模型='$selectedModelName' (请求索引=$modelIndex, 实际索引=$actualIndex)")

        val rawService = AIServiceFactory.createService(
            config = configWithSelectedModel,
            modelConfigManager = modelConfigManager,
            context = context
        )

        val requestLimitPerMinute = config.requestLimitPerMinute.coerceAtLeast(0)
        val maxConcurrentRequests = config.maxConcurrentRequests.coerceAtLeast(0)

        if (requestLimitPerMinute == 0 && maxConcurrentRequests == 0) {
            return rawService
        }

        val limiter =
            if (requestLimitPerMinute > 0) {
                RateLimiterRegistry.getOrCreate(
                    key = config.id,
                    maxRequestsPerMinute = requestLimitPerMinute
                )
            } else {
                null
            }

        val concurrencySemaphore =
            if (maxConcurrentRequests > 0) {
                RequestConcurrencyRegistry.getOrCreate(
                    key = config.id,
                    maxConcurrentRequests = maxConcurrentRequests
                )
            } else {
                null
            }

        return RateLimitedAIService(
            delegate = rawService,
            rateLimiter = limiter,
            concurrencySemaphore = concurrencySemaphore
        )
    }

    /**
     * 获取指定功能类型的模型参数列表
     * @param functionType 功能类型
     * @return 模型参数列表
     */
    suspend fun getModelParametersForFunction(
            functionType: FunctionType
    ): List<com.ai.assistance.operit.data.model.ModelParameter<*>> {
        ensureInitialized()
        val configMapping = functionalConfigManager.getConfigMappingForFunction(functionType)
        return modelConfigManager.getModelParametersForConfig(configMapping.configId)
    }

    /**
     * 获取指定功能类型的模型配置
     * @param functionType 功能类型
     * @return 模型配置数据
     */
    suspend fun getModelConfigForFunction(functionType: FunctionType): ModelConfigData {
        ensureInitialized()
        val configMapping = functionalConfigManager.getConfigMappingForFunction(functionType)
        return modelConfigManager.getModelConfigFlow(configMapping.configId).first()
    }

    /** 获取指定配置ID的模型配置 */
    suspend fun getModelConfigForConfig(configId: String): ModelConfigData {
        ensureInitialized()
        return modelConfigManager.getModelConfigFlow(configId).first()
    }

    /** 获取指定配置ID的模型参数 */
    suspend fun getModelParametersForConfig(
        configId: String
    ): List<com.ai.assistance.operit.data.model.ModelParameter<*>> {
        ensureInitialized()
        return modelConfigManager.getModelParametersForConfig(configId)
    }

    /**
     * 检查识图功能是否已配置
     * @return 如果识图功能配置启用了直接图片处理则返回true
     */
    suspend fun hasImageRecognitionConfigured(): Boolean {
        ensureInitialized()
        val configMapping = functionalConfigManager.getConfigMappingForFunction(FunctionType.IMAGE_RECOGNITION)
        val config = modelConfigManager.getModelConfigFlow(configMapping.configId).first()
        
        // 检查模型配置是否启用了直接图片处理
        return config.enableDirectImageProcessing
    }

    suspend fun hasAudioRecognitionConfigured(): Boolean {
        ensureInitialized()
        val configMapping = functionalConfigManager.getConfigMappingForFunction(FunctionType.AUDIO_RECOGNITION)
        val config = modelConfigManager.getModelConfigFlow(configMapping.configId).first()
        return config.enableDirectAudioProcessing
    }

    suspend fun hasVideoRecognitionConfigured(): Boolean {
        ensureInitialized()
        val configMapping = functionalConfigManager.getConfigMappingForFunction(FunctionType.VIDEO_RECOGNITION)
        val config = modelConfigManager.getModelConfigFlow(configMapping.configId).first()
        return config.enableDirectVideoProcessing
    }

}
