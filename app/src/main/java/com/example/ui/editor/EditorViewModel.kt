package com.example.ui.editor

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.ai.AdCreativePreset
import com.example.ai.AiIconGenerator
import com.example.ai.ImageAspectOption
import com.example.ai.NanoBananaImageStudio
import com.example.data.catalog.CatalogItem
import com.example.data.catalog.ElementsCatalog
import com.example.data.catalog.FontCombination
import com.example.data.catalog.VectorIconEntry
import com.example.data.repository.DesignRepository
import com.example.export.ArtboardExportEngine
import com.example.export.ExportResult
import com.example.export.VectorFileImporter
import com.example.image.BackgroundRemovalEngine
import com.example.image.EnhancePreset
import com.example.image.ImageEnhancerEngine
import com.example.model.BrushKind
import com.example.model.CanvasElement
import com.example.model.CanvasTextAlign
import com.example.model.ClipGroupElement
import com.example.model.ClipGroupHelper
import com.example.model.ClipMaskData
import com.example.model.CompoundPathEditorHelper
import com.example.model.CustomBrushExtractor
import com.example.model.CustomBrushRenderMode
import com.example.model.CustomBrushStore
import com.example.model.CustomImageBrush
import com.example.model.DesignClipboardStore
import com.example.model.DesignDocument
import com.example.model.DesignPage
import com.example.model.DrawPoint
import com.example.model.DrawStrokeElement
import com.example.model.ElementAnimation
import com.example.model.ElementBlendMode
import com.example.model.ElementEffect
import com.example.model.ExportFormat
import com.example.model.ExportQualityOption
import com.example.model.ImageElement
import com.example.model.ShapeElement
import com.example.model.ShapeKind
import com.example.model.StrokeStyle
import com.example.model.StudioToolMode
import com.example.model.TableElement
import com.example.model.TextElement
import com.example.model.TextMetricsHelper
import com.example.model.TightShapeGeometry
import com.example.model.VectorAnchorNode
import com.example.model.VectorIconElement
import com.example.model.VectorPathElement
import com.example.model.VariableWidthHelper
import com.example.model.WidthProfilePoint
import com.example.model.newId
import com.example.model.recomputeCurvatureHandles
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class EditorToolTab(val label: String) {
  ELEMENTS("Elements"),
  BLEND("Blend"),
  TEXT("Text"),
  GALLERY("Gallery"),
  UPLOADS("Uploads"),
  IMPORT("Import"),
  TOOLS("Tools"),
  PROJECTS("Projects"),
}

enum class ContextSheet {
  SHAPE_SWAP,
  SHAPE_EDIT,
  COLOR,
  STROKE_COLOR,
  BRUSH_COLOR,
  STYLE,
  CORNERS,
  FORMAT,
  ADVANCED,
  EFFECTS,
  EFFECT_COLOR,
  EFFECT_SECONDARY_COLOR,
  PATHFINDER,
  WARP,
  REFLECT,
  TRANSPARENCY,
  BLEND,
  LAYERS,
  POSITION,
  NUDGE,
  MORE,
  FONT,
  FONT_SIZE,
  TEXT_STYLES,
  TOOLS,
  TABLE_EDIT,
  ENHANCE,
  AI_EDIT,
}

enum class ReflectDirection(val label: String) {
  UP("Up"),
  DOWN("Down"),
  LEFT("Left"),
  RIGHT("Right"),
}

enum class AlignmentAction {
  LEFT,
  CENTER_H,
  RIGHT,
  TOP,
  MIDDLE_V,
  BOTTOM,
}

@Immutable
data class SnapGuide(
  val isVertical: Boolean,
  val artboardPos: Float,
)

@Immutable
data class DraftVectorNode(
  val x: Float,
  val y: Float,
  val handleInDx: Float = 0f,
  val handleInDy: Float = 0f,
  val handleOutDx: Float = 0f,
  val handleOutDy: Float = 0f,
  val isSmooth: Boolean = false,
)

@Immutable
data class VersionSnapshotItem(
  val index: Int,
  val label: String,
  val elementCount: Int,
)

@Immutable
data class ActiveTextSelection(
  val elementId: String,
  val start: Int,
  val end: Int,
) {
  val min: Int get() = minOf(start, end)
  val max: Int get() = maxOf(start, end)
  val isCollapsed: Boolean get() = start == end
}

@Immutable
data class EditorUiState(
  val isLoading: Boolean = true,
  val loadError: String? = null,
  val design: DesignDocument? = null,
  val selectedIds: Set<String> = emptySet(),
  val multiSelectMode: Boolean = false,
  val activeTab: EditorToolTab = EditorToolTab.TOOLS,
  val isToolPanelOpen: Boolean = false,
  val isToolsDockOpen: Boolean = false,
  val activeToolMode: StudioToolMode = StudioToolMode.SELECT,
  val shapeEditSubTool: StudioToolMode = StudioToolMode.SELECT,
  val activeContextSheet: ContextSheet? = null,
  val activeBrush: BrushKind? = null,
  val lastCustomBrush: BrushKind = BrushKind.MARKER,
  val hasCustomizedBrush: Boolean = false,
  val isBrushOptionsOpen: Boolean = false,
  val isEraserActive: Boolean = false,
  val customBrushes: List<CustomImageBrush> = emptyList(),
  val selectedCustomBrushCategory: String? = null,
  val activeCustomBrushId: String? = null,
  val isExtractingCustomBrush: Boolean = false,
  val customBrushStatusMessage: String? = null,
  val pendingAbrPack: com.example.model.AbrPackParseResult? = null,
  val brushColorHex: String = "#0F172A",
  val brushStrokeWidthPx: Float = 10f,
  val brushNibAngleDeg: Float = 0f,
  val brushNibRoundnessPct: Float = 100f,
  val savedPaintBrushWidthPx: Float = 16f,
  val savedPaintBrushNibAngleDeg: Float = BrushKind.MARKER.defaultNibAngleDeg,
  val savedPaintBrushNibRoundnessPct: Float = BrushKind.MARKER.defaultNibRoundnessPct,
  val draftPathNodes: List<DraftVectorNode> = emptyList(),
  val draftPathFillHex: String? = null,
  val pencilSmoothness: Float = com.example.model.PencilPathFitter.DEFAULT_SMOOTHNESS,
  val pencilAutoClose: Boolean = true,
  val pencilUseStroke: Boolean = true,
  val pencilFillHex: String? = null,
  val shapeBuilderMode: ShapeBuilderMode = ShapeBuilderMode.ADD,
  val selectedDraftNodeIndex: Int? = null,
  val isDirectNodeEditing: Boolean = false,
  val selectedVectorNodeIndex: Int? = null,
  val selectedVectorNodeIndices: Set<Int> = emptySet(),
  val selectedTouchCharIndex: Int? = null,
  val activeTextSelection: ActiveTextSelection? = null,
  val liquifyBrushSizeDp: Float = 44f,
  val liquifyBrushWidthDp: Float = 44f,
  val liquifyBrushHeightDp: Float = 44f,
  val liquifyBrushAngleDeg: Float = 0f,
  val liquifyIntensityPct: Float = 55f,
  val liquifyDetailLevel: Float = 4f,
  val liquifyComplexity: Int = 2,
  val liquifyShowBrushSize: Boolean = true,
  val liquifyAffectAnchors: Boolean = true,
  val liquifyAffectInHandles: Boolean = true,
  val liquifyAffectOutHandles: Boolean = true,
  val eyedropperTargetIds: Set<String> = emptySet(),
  val eyedropperAppliesToStroke: Boolean = false,
  val eyedropperGradientTargetStopIndex: Int? = null,
  val selectedGradientStopIndex: Int = 0,
  val zoomScale: Float = 1f,
  val panOffset: Offset = Offset.Zero,
  val showGrid: Boolean = false,
  val snapToGuides: Boolean = true,
  val isQuickFlowEnabled: Boolean = true,
  val highContrastGuides: Boolean = false,
  val activeGuides: List<SnapGuide> = emptyList(),
  val uploadedImagePaths: List<String> = emptyList(),
  val customFonts: List<com.example.model.CustomFontEntry> = emptyList(),
  val canUndo: Boolean = false,
  val canRedo: Boolean = false,
  val canPaste: Boolean = false,
  val canPasteStyle: Boolean = false,
  val versionCount: Int = 0,
  val isSaving: Boolean = false,
  val saveStatusLabel: String = "All changes saved",
  val isRemovingBackground: Boolean = false,
  val isEnhancingImage: Boolean = false,
  val isGeneratingAiIcon: Boolean = false,
  val aiIconStatusMessage: String? = null,
  val aiIconError: String? = null,
  val generatedAiIconPaths: List<String> = emptyList(),
  val isAiImageBusy: Boolean = false,
  val aiImageStatusMessage: String? = null,
  val aiImageError: String? = null,
  val generatedAiImagePaths: List<String> = emptyList(),
  val isExporting: Boolean = false,
  val isImporting: Boolean = false,
  val activeTaskLabel: String? = null,
  val latestExport: ExportResult? = null,
  val savedExportFormat: ExportFormat = ExportFormat.PNG,
  val savedExportScale: Float = 1f,
  val savedExportQuality: ExportQualityOption = ExportQualityOption.HIGH,
  val savedTransparentBg: Boolean = false,
  val messageBanner: String? = null,
) {
  val selectedElements: List<CanvasElement>
    get() {
      val page = design?.activePage ?: return emptyList()
      return page.elements.filter { it.id in selectedIds }
    }

  val primarySelected: CanvasElement?
    get() = selectedElements.lastOrNull()

  val isDrawingMode: Boolean
    get() = activeBrush != null || isEraserActive

  val isVectorDraftingMode: Boolean
    get() = activeToolMode == StudioToolMode.PEN || activeToolMode == StudioToolMode.CURVATURE

  val isPencilMode: Boolean
    get() = activeToolMode == StudioToolMode.PENCIL

  val isShapeBuilderMode: Boolean
    get() = activeToolMode == StudioToolMode.SHAPE_BUILDER

  val isGroupedSelection: Boolean
    get() {
      val sel = selectedElements
      if (sel.size == 1) {
        val only = sel.first()
        return only is VectorPathElement && TextMetricsHelper.hasMultipleOuterContours(only.compoundSvgPath)
      }
      if (sel.size < 2) return false
      val gid = sel.first().groupId ?: return false
      return sel.all { it.groupId == gid }
    }
}

class EditorViewModel(
  private val repository: DesignRepository,
  private val designId: String,
) : ViewModel() {

  private val _uiState = MutableStateFlow(EditorUiState())
  val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

  private val undoStack = ArrayDeque<DesignDocument>()
  private val redoStack = ArrayDeque<DesignDocument>()
  private val draftNodeRedoStack = ArrayDeque<DraftVectorNode>()
  private var copiedStyleElement: CanvasElement? = null
  private var autosaveJob: Job? = null
  private var exportJob: Job? = null
  private var importJob: Job? = null
  private var gestureSnapshotBeforeDrag: DesignDocument? = null
  private var inlineTextSnapshotBeforeEdit: DesignDocument? = null
  private var dragStartPositions: Map<String, Pair<Float, Float>> = emptyMap()
  private var dragCumDx: Float = 0f
  private var dragCumDy: Float = 0f
  private var appContext: Context? = null

  fun attachContext(context: Context) {
    appContext = context.applicationContext
    tightenLoadedPointTextsIfReady()
    refreshCanPaste(context)
  }

  fun refreshCanPaste(context: Context? = appContext) {
    val ctx = context ?: appContext
    val can =
      DesignClipboardStore.hasElements() ||
        (ctx != null && DesignClipboardStore.hasSystemClipboardImageCandidate(ctx))
    if (_uiState.value.canPaste != can) {
      _uiState.update { it.copy(canPaste = can) }
    }
  }

  private fun tightenLoadedPointTextsIfReady() {
    val ctx = appContext ?: return
    val currentDoc = _uiState.value.design ?: return
    var changed = false
    val newPages =
      currentDoc.pages.map { page ->
        val newEls =
          page.elements.map { el ->
            if (el is TextElement && !el.isTextBox && kotlin.math.abs(el.curveDegrees) < 1f) {
              val fitted = TextMetricsHelper.fitPointText(ctx, el)
              if (kotlin.math.abs(fitted.width - el.width) > 1.5f || kotlin.math.abs(fitted.height - el.height) > 1.5f) {
                changed = true
                fitted
              } else el
            } else el
          }
        page.copy(elements = newEls)
      }
    if (changed) {
      _uiState.update { it.copy(design = currentDoc.copy(pages = newPages)) }
    }
  }

  init {
    loadDesign()
  }

  fun loadDesign() {
    viewModelScope.launch {
      _uiState.update { it.copy(isLoading = true, loadError = null) }
      repository
        .getDesign(designId)
        .onSuccess { doc ->
          if (doc == null) {
            _uiState.update { it.copy(isLoading = false, loadError = "Design not found.") }
          } else {
            undoStack.clear()
            redoStack.clear()
            draftNodeRedoStack.clear()
            _uiState.update {
              it.copy(
                isLoading = false,
                design = doc,
                canUndo = false,
                canRedo = false,
                canPaste =
                  DesignClipboardStore.hasElements() ||
                    (appContext?.let { DesignClipboardStore.hasSystemClipboardImageCandidate(it) } == true),
                versionCount = 0,
                saveStatusLabel = "All changes saved",
              )
            }
            tightenLoadedPointTextsIfReady()
          }
        }
        .onFailure { err ->
          _uiState.update {
            it.copy(
              isLoading = false,
              loadError = err.localizedMessage ?: "Failed to load design.",
            )
          }
        }
    }
  }

  fun loadUploadsDirectory(context: Context) {
    attachContext(context)
    viewModelScope.launch(Dispatchers.IO) {
      val dir = File(context.filesDir, "uploads").apply { mkdirs() }
      val files =
        dir.listFiles()
          ?.filter { it.isFile }
          ?.sortedByDescending { it.lastModified() }
          ?.map { it.absolutePath }
          .orEmpty()
      _uiState.update { it.copy(uploadedImagePaths = files) }
    }
  }

  fun loadCustomFontsDirectory(context: Context) {
    viewModelScope.launch(Dispatchers.IO) {
      val loaded = com.example.model.StudioFonts.listCustomFonts(context)
      _uiState.update { it.copy(customFonts = loaded) }
    }
  }

  fun loadCustomBrushes(context: Context) {
    attachContext(context)
    viewModelScope.launch {
      val loaded = CustomBrushStore.loadAll(context)
      _uiState.update { state ->
        val stillExists = state.activeCustomBrushId?.let { id -> loaded.any { it.id == id } } ?: false
        state.copy(
          customBrushes = loaded,
          activeCustomBrushId = if (stillExists) state.activeCustomBrushId else null,
        )
      }
    }
  }

  fun createCustomBrushFromImage(context: Context, uri: Uri) {
    attachContext(context)
    if (_uiState.value.isExtractingCustomBrush) return
    val nextNumber = _uiState.value.customBrushes.size + 1
    _uiState.update {
      it.copy(
        isExtractingCustomBrush = true,
        customBrushStatusMessage = "Loading image…",
      )
    }
    viewModelScope.launch {
      val result =
        CustomBrushExtractor.createBrushFromUri(
          context = context,
          uri = uri,
          brushNumber = nextNumber,
          onStatusUpdate = { status ->
            _uiState.update { it.copy(customBrushStatusMessage = status) }
          },
        )
      result.onFailure { err ->
        _uiState.update {
          it.copy(
            isExtractingCustomBrush = false,
            customBrushStatusMessage = null,
            messageBanner = err.localizedMessage?.takeIf { m -> m.isNotBlank() }
              ?: "Could not extract brush from image",
          )
        }
        return@launch
      }
      val outcome = result.getOrThrow()
      val extracted = outcome.brush
      val nextList = listOf(extracted) + _uiState.value.customBrushes
      CustomBrushStore.saveAll(context, nextList)
      val bannerMsg =
        when {
          outcome.usedAiVision -> "AI created '${extracted.name}' (${extracted.renderMode.label})"
          !outcome.notice.isNullOrBlank() -> "Created '${extracted.name}' · ${outcome.notice}"
          else -> "Created '${extracted.name}' from image"
        }
      _uiState.update {
        it.copy(
          customBrushes = nextList,
          selectedCustomBrushCategory = extracted.category,
          activeCustomBrushId = extracted.id,
          isExtractingCustomBrush = false,
          customBrushStatusMessage = null,
          activeToolMode = StudioToolMode.PAINT_BRUSH,
          activeBrush = BrushKind.MARKER,
          lastCustomBrush = BrushKind.MARKER,
          hasCustomizedBrush = true,
          isEraserActive = false,
          isBrushOptionsOpen = true,
          brushStrokeWidthPx = extracted.defaultWidthPx,
          brushColorHex = extracted.dominantColorHex,
          brushNibAngleDeg = 0f,
          selectedIds = emptySet(),
          activeContextSheet = null,
          isToolPanelOpen = false,
          messageBanner = bannerMsg,
        )
      }
    }
  }

  fun importAbrBrushFile(context: Context, uri: Uri, displayName: String? = null) {
    attachContext(context)
    if (_uiState.value.isExtractingCustomBrush) return
    _uiState.update {
      it.copy(
        isExtractingCustomBrush = true,
        customBrushStatusMessage = "READING .ABR PACK…",
      )
    }
    viewModelScope.launch {
      val result = com.example.model.AbrBrushParser.parseFromUri(context, uri, displayName)
      result.onFailure { err ->
        _uiState.update {
          it.copy(
            isExtractingCustomBrush = false,
            customBrushStatusMessage = null,
            messageBanner = err.localizedMessage?.takeIf { m -> m.isNotBlank() }
              ?: "Could not read Photoshop .abr brush file",
          )
        }
        return@launch
      }
      val pack = result.getOrThrow()
      if (pack.brushes.size == 1) {
        val entry = pack.brushes.first()
        val savedBrush =
          com.example.model.AbrBrushParser.persistEntry(
            context = context,
            entry = entry,
            categoryName = pack.packName,
          )
        if (!entry.previewBitmap.isRecycled) entry.previewBitmap.recycle()
        val nextList = listOf(savedBrush) + _uiState.value.customBrushes
        CustomBrushStore.saveAll(context, nextList)
        _uiState.update {
          it.copy(
            customBrushes = nextList,
            selectedCustomBrushCategory = savedBrush.category,
            activeCustomBrushId = savedBrush.id,
            isExtractingCustomBrush = false,
            customBrushStatusMessage = null,
            activeToolMode = StudioToolMode.PAINT_BRUSH,
            activeBrush = BrushKind.MARKER,
            lastCustomBrush = BrushKind.MARKER,
            hasCustomizedBrush = true,
            isEraserActive = false,
            isBrushOptionsOpen = true,
            brushStrokeWidthPx = savedBrush.defaultWidthPx,
            brushColorHex = savedBrush.dominantColorHex,
            brushNibAngleDeg = savedBrush.defaultAngleDeg,
            brushNibRoundnessPct = savedBrush.defaultRoundnessPct,
            selectedIds = emptySet(),
            activeContextSheet = null,
            isToolPanelOpen = false,
            messageBanner = "Added '${savedBrush.name}' to folder '${savedBrush.category}'",
          )
        }
      } else {
        _uiState.update {
          it.copy(
            isExtractingCustomBrush = false,
            customBrushStatusMessage = null,
            pendingAbrPack = pack,
          )
        }
      }
    }
  }

  fun confirmImportAbrPack(context: Context, selectedTempIds: Set<String>) {
    val pack = _uiState.value.pendingAbrPack ?: return
    if (selectedTempIds.isEmpty()) return
    _uiState.update {
      it.copy(
        pendingAbrPack = null,
        isExtractingCustomBrush = true,
        customBrushStatusMessage = "SAVING BRUSHES…",
      )
    }
    viewModelScope.launch {
      val chosen = pack.brushes.filter { it.tempId in selectedTempIds }
      val savedList = ArrayList<CustomImageBrush>(chosen.size)
      for (entry in chosen) {
        savedList.add(
          com.example.model.AbrBrushParser.persistEntry(
            context = context,
            entry = entry,
            categoryName = pack.packName,
          )
        )
      }
      for (entry in pack.brushes) {
        if (!entry.previewBitmap.isRecycled) entry.previewBitmap.recycle()
      }
      if (savedList.isEmpty()) {
        _uiState.update {
          it.copy(isExtractingCustomBrush = false, customBrushStatusMessage = null)
        }
        return@launch
      }
      val nextAll = savedList + _uiState.value.customBrushes
      CustomBrushStore.saveAll(context, nextAll)
      val first = savedList.first()
      _uiState.update {
        it.copy(
          customBrushes = nextAll,
          selectedCustomBrushCategory = first.category,
          activeCustomBrushId = first.id,
          isExtractingCustomBrush = false,
          customBrushStatusMessage = null,
          activeToolMode = StudioToolMode.PAINT_BRUSH,
          activeBrush = BrushKind.MARKER,
          lastCustomBrush = BrushKind.MARKER,
          hasCustomizedBrush = true,
          isEraserActive = false,
          isBrushOptionsOpen = true,
          brushStrokeWidthPx = first.defaultWidthPx,
          brushColorHex = first.dominantColorHex,
          brushNibAngleDeg = first.defaultAngleDeg,
          brushNibRoundnessPct = first.defaultRoundnessPct,
          selectedIds = emptySet(),
          activeContextSheet = null,
          isToolPanelOpen = false,
          messageBanner = "Added ${savedList.size} brush${if (savedList.size == 1) "" else "es"} to folder '${first.category}'",
        )
      }
    }
  }

  fun dismissAbrPack() {
    val pack = _uiState.value.pendingAbrPack
    _uiState.update { it.copy(pendingAbrPack = null) }
    pack?.brushes?.forEach { if (!it.previewBitmap.isRecycled) it.previewBitmap.recycle() }
  }

  fun updateCustomBrushDynamics(
    brushId: String,
    useSoftTip: Boolean? = null,
    spacingPct: Float? = null,
    scatterPct: Float? = null,
    scatterCount: Int? = null,
    sizeJitterPct: Float? = null,
    angleJitterPct: Float? = null,
    flowPct: Float? = null,
    flipX: Boolean? = null,
    flipY: Boolean? = null,
  ) {
    var updatedList: List<CustomImageBrush>? = null
    _uiState.update { state ->
      val next =
        state.customBrushes.map { b ->
          if (b.id != brushId) b
          else b.copy(
            useSoftTip = useSoftTip ?: b.useSoftTip,
            spacingPct = spacingPct?.coerceIn(5f, 250f) ?: b.spacingPct,
            scatterPct = scatterPct?.coerceIn(0f, 300f) ?: b.scatterPct,
            scatterCount = scatterCount?.coerceIn(1, 8) ?: b.scatterCount,
            sizeJitterPct = sizeJitterPct?.coerceIn(0f, 100f) ?: b.sizeJitterPct,
            angleJitterPct = angleJitterPct?.coerceIn(0f, 100f) ?: b.angleJitterPct,
            flowPct = flowPct?.coerceIn(10f, 100f) ?: b.flowPct,
            flipX = flipX ?: b.flipX,
            flipY = flipY ?: b.flipY,
          )
        }
      updatedList = next
      state.copy(customBrushes = next)
    }
    val toSave = updatedList ?: return
    val ctx = appContext ?: return
    viewModelScope.launch { CustomBrushStore.saveAll(ctx, toSave) }
  }

  fun selectCustomBrush(brushId: String) {
    _uiState.update { state ->
      val brush = state.customBrushes.firstOrNull { it.id == brushId } ?: return@update state
      state.copy(
        activeCustomBrushId = brush.id,
        activeToolMode = StudioToolMode.PAINT_BRUSH,
        activeBrush = BrushKind.MARKER,
        lastCustomBrush = BrushKind.MARKER,
        hasCustomizedBrush = true,
        isEraserActive = false,
        brushStrokeWidthPx = brush.defaultWidthPx,
        brushColorHex = brush.dominantColorHex,
        brushNibAngleDeg = brush.defaultAngleDeg,
        brushNibRoundnessPct = brush.defaultRoundnessPct,
        selectedIds = emptySet(),
        activeContextSheet = null,
        isToolPanelOpen = false,
      )
    }
  }

  fun updateCustomBrush(
    brushId: String,
    renderMode: CustomBrushRenderMode? = null,
    spacingPct: Float? = null,
    followPath: Boolean? = null,
    tintWithColor: Boolean? = null,
  ) {
    var updatedList: List<CustomImageBrush>? = null
    _uiState.update { state ->
      val idx = state.customBrushes.indexOfFirst { it.id == brushId }
      if (idx < 0) return@update state
      val next =
        state.customBrushes.map { b ->
          if (b.id != brushId) b
          else b.copy(
            renderMode = renderMode ?: b.renderMode,
            spacingPct = spacingPct?.coerceIn(5f, 150f) ?: b.spacingPct,
            followPath = followPath ?: b.followPath,
            tintWithColor = tintWithColor ?: b.tintWithColor,
          )
        }
      updatedList = next
      state.copy(customBrushes = next)
    }
    val toSave = updatedList ?: return
    val ctx = appContext ?: return
    viewModelScope.launch { CustomBrushStore.saveAll(ctx, toSave) }
  }

  fun selectCustomBrushCategory(category: String?) {
    _uiState.update { state ->
      state.copy(selectedCustomBrushCategory = category?.trim()?.takeIf { it.isNotEmpty() })
    }
  }

  fun deleteCustomBrush(brushId: String) {
    var removedBrush: CustomImageBrush? = null
    var nextList: List<CustomImageBrush>? = null
    _uiState.update { state ->
      val target = state.customBrushes.firstOrNull { it.id == brushId } ?: return@update state
      removedBrush = target
      val remaining = state.customBrushes.filterNot { it.id == brushId }
      nextList = remaining
      val activeCat = state.selectedCustomBrushCategory
      val nextCat =
        if (activeCat != null && remaining.none { it.category.equals(activeCat, ignoreCase = true) }) {
          null
        } else {
          activeCat
        }
      state.copy(
        customBrushes = remaining,
        selectedCustomBrushCategory = nextCat,
        activeCustomBrushId = if (state.activeCustomBrushId == brushId) null else state.activeCustomBrushId,
        messageBanner = "Deleted ${target.name}",
      )
    }
    val ctx = appContext ?: return
    val toSave = nextList ?: return
    val deleted = removedBrush
    viewModelScope.launch {
      CustomBrushStore.saveAll(ctx, toSave)
      if (deleted != null) CustomBrushStore.deleteStampFile(deleted.stampFilePath)
    }
  }

  fun deleteCustomBrushCategory(category: String) {
    val cleanCat = category.trim()
    if (cleanCat.isEmpty()) return
    var removedList: List<CustomImageBrush> = emptyList()
    var nextList: List<CustomImageBrush>? = null
    _uiState.update { state ->
      val toRemove = state.customBrushes.filter { it.category.equals(cleanCat, ignoreCase = true) }
      if (toRemove.isEmpty()) return@update state
      removedList = toRemove
      val removedIds = toRemove.map { it.id }.toSet()
      val remaining = state.customBrushes.filterNot { it.id in removedIds }
      nextList = remaining
      val nextActiveId =
        if (state.activeCustomBrushId != null && state.activeCustomBrushId in removedIds) {
          null
        } else {
          state.activeCustomBrushId
        }
      state.copy(
        customBrushes = remaining,
        selectedCustomBrushCategory =
          if (state.selectedCustomBrushCategory?.equals(cleanCat, ignoreCase = true) == true) null
          else state.selectedCustomBrushCategory,
        activeCustomBrushId = nextActiveId,
        messageBanner = "Deleted folder '$cleanCat' (${toRemove.size} brush${if (toRemove.size == 1) "" else "es"})",
      )
    }
    val ctx = appContext ?: return
    val toSave = nextList ?: return
    viewModelScope.launch {
      CustomBrushStore.saveAll(ctx, toSave)
      for (b in removedList) {
        CustomBrushStore.deleteStampFile(b.stampFilePath)
      }
    }
  }

  fun importCustomFont(context: Context, uri: Uri, isBangla: Boolean = false) {
    importCustomFonts(context, listOf(uri), isBangla = isBangla)
  }

  fun importCustomFonts(context: Context, uris: List<Uri>, isBangla: Boolean = false) {
    if (uris.isEmpty()) return
    viewModelScope.launch {
      val results =
        withContext(Dispatchers.IO) {
          val imported = mutableListOf<Pair<String, String>>()
          val dir = com.example.model.StudioFonts.customFontsDir(context)
          val banglaHintRegex =
            Regex("bangla|bengali|lipi|kalpurush|solaiman|siyam|hind|noto|baloo|tiro|atma|galada|mina|nikosh|bijoy|unicode|vrinda|sutonny|bornomala|ekush|charu|mukto|bensen|hadi|nilima|alkatra|anek", RegexOption.IGNORE_CASE)
          for (uri in uris) {
            try {
              var rawName: String? = null
              context.contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
              )?.use { cursor ->
                if (cursor.moveToFirst()) {
                  val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                  if (idx >= 0) rawName = cursor.getString(idx)
                }
              }
              val cleanOrig = (rawName ?: "custom_font.ttf").replace(Regex("[^A-Za-z0-9._-]"), "_")
              val ext =
                when {
                  cleanOrig.endsWith(".otf", ignoreCase = true) -> "otf"
                  cleanOrig.endsWith(".ttc", ignoreCase = true) -> "ttc"
                  cleanOrig.endsWith(".ttf", ignoreCase = true) -> "ttf"
                  else -> "ttf"
                }
              val stem = cleanOrig.substringBeforeLast('.').ifBlank { "CustomFont" }.take(36)
              val detectedBangla = isBangla || banglaHintRegex.containsMatchIn(rawName.orEmpty())
              val langPrefix = if (detectedBangla) "bn__" else "en__"
              val fileName = "${langPrefix}${stem}_${System.currentTimeMillis()}_${imported.size}.$ext"
              val outFile = File(dir, fileName)
              context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(outFile).use { output -> input.copyTo(output) }
              }
              if (!outFile.exists() || outFile.length() < 64L) {
                outFile.delete()
                continue
              }
              val tf = android.graphics.Typeface.createFromFile(outFile)
              if (tf == null) {
                outFile.delete()
                continue
              }
              imported.add(
                com.example.model.StudioFonts.customFontKeyForFile(outFile.name) to stem.replace('_', ' ')
              )
            } catch (_: Exception) {
              // skip invalid item
            }
          }
          imported
        }

      if (results.isEmpty()) {
        _uiState.update { it.copy(messageBanner = "Please select a valid .ttf, .otf, or .ttc Unicode font file") }
        return@launch
      }

      loadCustomFontsDirectory(context)
      val (fontKey, displayTitle) = results.last()
      val selectedText = _uiState.value.primarySelected as? TextElement
      if (selectedText != null) {
        commitMutation { doc ->
          doc.updateActivePage { page ->
            page.copy(
              elements =
                page.elements.map { el ->
                  if (el.id == selectedText.id && el is TextElement) {
                    val updated = el.copy(fontFamilyKey = fontKey)
                    if (!updated.isTextBox) TextMetricsHelper.fitPointText(context.applicationContext, updated)
                    else updated
                  } else el
                }
            )
          }
        }
        val msg =
          if (results.size > 1) "Imported ${results.size} fonts • Applied $displayTitle"
          else "Applied font: $displayTitle"
        _uiState.update { it.copy(messageBanner = msg) }
      } else {
        addTextPreset(
          label = displayTitle,
          text = "Custom Font Preview",
          fontSizeSp = 56f,
          isBold = false,
          fontKey = fontKey,
        )
        val msg =
          if (results.size > 1) "Imported ${results.size} Unicode fonts"
          else "Imported Unicode font: $displayTitle"
        _uiState.update { it.copy(messageBanner = msg) }
      }
    }
  }

  fun insertSampleGraphicToCanvas(context: Context) {
    val sample =
      ElementsCatalog.graphicItems.firstOrNull { it.id == "gfx_rocket" }
        ?: ElementsCatalog.graphicItems.firstOrNull()
        ?: return
    addCatalogGraphic(context, sample, customTintHex = null)
  }

  fun loadAiIconsDirectory(context: Context) {
    viewModelScope.launch(Dispatchers.IO) {
      val dir = File(context.filesDir, "ai_icons").apply { mkdirs() }
      val files =
        dir.listFiles()
          ?.filter { it.isFile }
          ?.sortedByDescending { it.lastModified() }
          ?.map { it.absolutePath }
          .orEmpty()
      _uiState.update { it.copy(generatedAiIconPaths = files) }
    }
  }

  fun clearAiIconError() {
    _uiState.update { it.copy(aiIconError = null) }
  }

  fun generateAiIcon(context: Context, prompt: String, styleLabel: String) {
    if (_uiState.value.isGeneratingAiIcon) return
    viewModelScope.launch {
      _uiState.update {
        it.copy(
          isGeneratingAiIcon = true,
          aiIconStatusMessage = "Connecting to AI…",
          aiIconError = null,
        )
      }
      AiIconGenerator.generateIcon(
        context = context,
        prompt = prompt,
        styleLabel = styleLabel,
        onStatusUpdate = { status ->
          _uiState.update { it.copy(aiIconStatusMessage = status) }
        },
      )
        .onSuccess { res ->
          loadAiIconsDirectory(context)
          addImageFromPath(res.filePath, elementName = res.title, preferredSizeFrac = 0.34f)
          _uiState.update {
            it.copy(
              isGeneratingAiIcon = false,
              aiIconStatusMessage = null,
              aiIconError = null,
              messageBanner = "Generated AI icon: ${res.title}",
            )
          }
        }
        .onFailure { err ->
          _uiState.update {
            it.copy(
              isGeneratingAiIcon = false,
              aiIconStatusMessage = null,
              aiIconError = err.localizedMessage ?: "AI generation failed.",
            )
          }
        }
    }
  }

  fun loadAiStudioImagesDirectory(context: Context) {
    viewModelScope.launch(Dispatchers.IO) {
      val files = NanoBananaImageStudio.listStudioImages(context)
      _uiState.update { it.copy(generatedAiImagePaths = files) }
    }
  }

  fun clearAiImageError() {
    _uiState.update { it.copy(aiImageError = null) }
  }

  fun generateAiStudioImageForCanvas(
    context: Context,
    prompt: String,
    preset: AdCreativePreset,
    aspectOption: ImageAspectOption,
  ) {
    if (_uiState.value.isAiImageBusy) return
    viewModelScope.launch {
      _uiState.update {
        it.copy(
          isAiImageBusy = true,
          aiImageStatusMessage = "Preparing ${aspectOption.label} visual (Free Fast AI)…",
          aiImageError = null,
        )
      }
      NanoBananaImageStudio.createImage(
        context = context,
        prompt = prompt,
        preset = preset,
        aspectOption = aspectOption,
        leaveCopySafeSpace = false,
        engine = com.example.ai.ImageStudioEngine.FREE_FAST_CLOUD,
        onStatusUpdate = { status ->
          _uiState.update { it.copy(aiImageStatusMessage = status) }
        },
      )
        .onSuccess { res ->
          loadAiStudioImagesDirectory(context)
          addImageFromPath(res.filePath, elementName = "AI Ad Visual", preferredSizeFrac = 0.78f)
          _uiState.update {
            it.copy(
              isAiImageBusy = false,
              aiImageStatusMessage = null,
              aiImageError = null,
              messageBanner = "Added AI image (${res.width}×${res.height})",
            )
          }
        }
        .onFailure { err ->
          val msg = err.localizedMessage ?: "AI image generation failed."
          _uiState.update {
            it.copy(
              isAiImageBusy = false,
              aiImageStatusMessage = null,
              aiImageError = msg,
            )
          }
        }
    }
  }

  fun selectTab(tab: EditorToolTab) {
    if (tab == EditorToolTab.BLEND) {
      openBlendFromBottomBar()
      return
    }
    if (tab == EditorToolTab.ELEMENTS || tab == EditorToolTab.IMPORT) {
      return
    }
    if (tab == EditorToolTab.TOOLS) {
      _uiState.update { state ->
        state.copy(
          activeTab = EditorToolTab.TOOLS,
          isToolsDockOpen = !state.isToolsDockOpen,
          isToolPanelOpen = false,
        )
      }
      return
    }
    _uiState.update { state ->
      val sameTab = state.activeTab == tab
      state.copy(
        activeTab = tab,
        isToolsDockOpen = false,
        isToolPanelOpen = if (sameTab) !state.isToolPanelOpen else true,
      )
    }
  }

  fun openBlendFromBottomBar() {
    val state = _uiState.value
    if (state.selectedIds.isNotEmpty()) {
      openContextSheet(ContextSheet.BLEND, forceOpen = true)
      return
    }
    val page = state.design?.activePage
    val target =
      page?.elements?.lastOrNull { it.isVisible && !it.isLocked }
        ?: page?.elements?.lastOrNull()
    if (target == null) {
      _uiState.update {
        it.copy(
          isToolsDockOpen = false,
          isToolPanelOpen = false,
          messageBanner = "Add an image, shape, icon, or text first to apply Blending Options.",
        )
      }
      return
    }
    _uiState.update {
      it.copy(
        selectedIds = setOf(target.id),
        activeContextSheet = ContextSheet.BLEND,
        isToolsDockOpen = false,
        isToolPanelOpen = false,
        activeToolMode = StudioToolMode.SELECT,
      )
    }
  }

  fun closeToolPanel() {
    _uiState.update { it.copy(isToolPanelOpen = false) }
  }

  fun dismissToolsPopup() {
    _uiState.update { it.copy(isToolsDockOpen = false) }
  }

  fun closeToolsDock() {
    if (_uiState.value.draftPathNodes.size >= 2) {
      finishDraftPath(close = false)
    } else {
      draftNodeRedoStack.clear()
      _uiState.update {
        it.copy(
          draftPathNodes = emptyList(),
          selectedDraftNodeIndex = null,
          canUndo = undoStack.isNotEmpty(),
          canRedo = redoStack.isNotEmpty(),
        )
      }
    }
    _uiState.update {
      it.copy(
        isToolsDockOpen = false,
        isBrushOptionsOpen = false,
        activeBrush = null,
        isEraserActive = false,
        isDirectNodeEditing = false,
        selectedVectorNodeIndex = null,
        selectedVectorNodeIndices = emptySet(),
        activeToolMode = StudioToolMode.SELECT,
      )
    }
  }

  fun selectStudioTool(mode: StudioToolMode) {
    // Auto-commit any in-progress Pen/Curvature path before switching away from PEN/CURVATURE
    if (_uiState.value.isVectorDraftingMode &&
      mode != StudioToolMode.PEN &&
      mode != StudioToolMode.CURVATURE &&
      _uiState.value.draftPathNodes.size >= 2
    ) {
      finishDraftPath(close = false)
    } else if (mode != StudioToolMode.PEN && mode != StudioToolMode.CURVATURE) {
      draftNodeRedoStack.clear()
      _uiState.update {
        it.copy(
          draftPathNodes = emptyList(),
          selectedDraftNodeIndex = null,
          canUndo = undoStack.isNotEmpty(),
          canRedo = redoStack.isNotEmpty(),
        )
      }
    }
    if (mode != StudioToolMode.PAINT_BRUSH) {
      _uiState.update { it.copy(isBrushOptionsOpen = false) }
    }

    when (mode) {
      StudioToolMode.SELECT -> {
        _uiState.update {
          it.copy(
            activeToolMode = mode,
            activeBrush = null,
            isEraserActive = false,
            multiSelectMode = false,
            isDirectNodeEditing = false,
            selectedVectorNodeIndex = null,
            selectedVectorNodeIndices = emptySet(),
            activeContextSheet = null,
            isToolsDockOpen = false,
          )
        }
      }
      StudioToolMode.DIRECT_SELECT -> {
        val sel = _uiState.value.primarySelected
        if (sel is ShapeElement && !sel.isLocked) {
          convertSelectedShapeToEditablePath()
        } else if (sel is VectorPathElement) {
          val flatCount = CompoundPathEditorHelper.getFlatNodes(sel).size
          _uiState.update {
            val validMulti = it.selectedVectorNodeIndices.filter { idx -> idx in 0 until flatCount }.toSet()
            val nextIdx =
              it.selectedVectorNodeIndex?.takeIf { idx -> idx in 0 until flatCount }
                ?: validMulti.lastOrNull()
                ?: 0.takeIf { _ -> flatCount > 0 }
            it.copy(
              activeToolMode = mode,
              activeBrush = null,
              isEraserActive = false,
              isDirectNodeEditing = true,
              isToolsDockOpen = false,
              activeContextSheet = null,
              selectedVectorNodeIndex = nextIdx,
              selectedVectorNodeIndices = if (validMulti.isNotEmpty()) validMulti else setOfNotNull(nextIdx),
            )
          }
        } else {
          _uiState.update {
            it.copy(
              activeToolMode = mode,
              activeBrush = null,
              isEraserActive = false,
              isDirectNodeEditing = true,
              multiSelectMode = false,
              activeContextSheet = null,
              isToolsDockOpen = false,
              messageBanner = "Direct Select: Tap a shape or path to edit anchor points",
            )
          }
        }
      }
      StudioToolMode.ADD_ANCHOR_POINT,
      StudioToolMode.DELETE_ANCHOR_POINT,
      StudioToolMode.ANCHOR_POINT -> {
        val sel = _uiState.value.primarySelected
        if (sel is ShapeElement && !sel.isLocked && !sel.isFrame) {
          convertShapeToEditablePath(sel.id, nextToolMode = mode)
        } else {
          val banner =
            when (mode) {
              StudioToolMode.ADD_ANCHOR_POINT -> "Add Anchor: Tap any segment of a path to insert a point"
              StudioToolMode.DELETE_ANCHOR_POINT -> "Delete Anchor: Tap an anchor point to remove it"
              else -> "Anchor Point: Tap or drag an anchor to convert corner ↔ curve handles"
            }
          _uiState.update {
            it.copy(
              activeToolMode = mode,
              activeBrush = null,
              isEraserActive = false,
              isDirectNodeEditing = true,
              isToolsDockOpen = false,
              activeContextSheet = null,
              messageBanner = banner,
            )
          }
        }
      }
      StudioToolMode.PEN -> {
        _uiState.update {
          it.copy(
            activeToolMode = mode,
            activeBrush = null,
            isEraserActive = false,
            isDirectNodeEditing = false,
            selectedIds = emptySet(),
            activeContextSheet = null,
            isToolsDockOpen = false,
            brushStrokeWidthPx = 6f,
          )
        }
      }
      StudioToolMode.CURVATURE -> {
        _uiState.update {
          it.copy(
            activeToolMode = mode,
            activeBrush = null,
            isEraserActive = false,
            isDirectNodeEditing = false,
            selectedIds = emptySet(),
            activeContextSheet = null,
            isToolsDockOpen = false,
            brushStrokeWidthPx = 6f,
          )
        }
      }
      StudioToolMode.PENCIL -> {
        _uiState.update {
          val saneWidth = if (it.brushStrokeWidthPx <= 0.5f) 4f else it.brushStrokeWidthPx.coerceIn(1f, 40f)
          it.copy(
            activeToolMode = mode,
            activeBrush = null,
            activeCustomBrushId = null,
            isEraserActive = false,
            isBrushOptionsOpen = false,
            isDirectNodeEditing = false,
            brushStrokeWidthPx = saneWidth,
            selectedIds = emptySet(),
            activeContextSheet = null,
            isToolsDockOpen = false,
          )
        }
      }
      StudioToolMode.PAINT_BRUSH -> {
        _uiState.update {
          val activeCustom = it.activeCustomBrushId?.let { id -> it.customBrushes.firstOrNull { b -> b.id == id } }
          val brush = if (activeCustom != null) BrushKind.MARKER else if (it.hasCustomizedBrush) it.lastCustomBrush else BrushKind.MARKER
          val angle = if (activeCustom != null) it.brushNibAngleDeg else if (it.hasCustomizedBrush) it.savedPaintBrushNibAngleDeg else BrushKind.MARKER.defaultNibAngleDeg
          val roundness = if (activeCustom != null) it.brushNibRoundnessPct else if (it.hasCustomizedBrush) it.savedPaintBrushNibRoundnessPct else BrushKind.MARKER.defaultNibRoundnessPct
          val width = if (activeCustom != null) it.brushStrokeWidthPx else if (it.hasCustomizedBrush) it.savedPaintBrushWidthPx else 16f
          it.copy(
            activeToolMode = mode,
            activeBrush = brush,
            lastCustomBrush = brush,
            brushNibAngleDeg = angle,
            brushNibRoundnessPct = roundness,
            brushStrokeWidthPx = width,
            isEraserActive = false,
            isBrushOptionsOpen = false,
            isDirectNodeEditing = false,
            selectedIds = emptySet(),
            activeContextSheet = null,
            isToolsDockOpen = false,
          )
        }
      }
      StudioToolMode.ERASER -> {
        _uiState.update {
          it.copy(
            activeToolMode = mode,
            activeBrush = null,
            isEraserActive = true,
            isDirectNodeEditing = false,
            selectedIds = emptySet(),
            activeContextSheet = null,
            isToolsDockOpen = false,
          )
        }
      }
      StudioToolMode.TEXT_TOOL -> {
        _uiState.update { it.copy(activeToolMode = StudioToolMode.SELECT, isToolsDockOpen = false, isDirectNodeEditing = false, selectedTouchCharIndex = null) }
        addTextPreset("Type", "Lorem ipsum", 68f, false, "space_grotesk", isTextBox = false)
      }
      StudioToolMode.AREA_TYPE_TOOL -> {
        val sel = _uiState.value.primarySelected
        if (sel is ShapeElement || sel is VectorPathElement) {
          attachAreaTypeToElement(sel.id, isVertical = false)
        } else if (sel is TextElement) {
          _uiState.update { it.copy(activeToolMode = StudioToolMode.SELECT, isToolsDockOpen = false, isDirectNodeEditing = false, selectedTouchCharIndex = null) }
          updateSelectedText { it.copy(isTextBox = true, isVertical = false, curveDegrees = 0f, pathSvgD = null) }
        } else {
          _uiState.update {
            it.copy(
              activeToolMode = StudioToolMode.AREA_TYPE_TOOL,
              isToolsDockOpen = false,
              isDirectNodeEditing = false,
              selectedTouchCharIndex = null,
              messageBanner = "Area Type: Drag on canvas to draw a text box, or tap a shape",
            )
          }
        }
      }
      StudioToolMode.TYPE_ON_PATH_TOOL -> {
        val sel = _uiState.value.primarySelected
        if (sel is ShapeElement || sel is VectorPathElement) {
          attachTypeOnPathToElement(sel.id, isVertical = false)
        } else {
          _uiState.update {
            it.copy(
              activeToolMode = StudioToolMode.TYPE_ON_PATH_TOOL,
              isToolsDockOpen = false,
              isDirectNodeEditing = false,
              selectedTouchCharIndex = null,
              messageBanner = "Type on a Path: Tap any shape, line, or Pen path",
            )
          }
        }
      }
      StudioToolMode.VERTICAL_TYPE_TOOL -> {
        val sel = _uiState.value.primarySelected
        _uiState.update { it.copy(activeToolMode = StudioToolMode.SELECT, isToolsDockOpen = false, isDirectNodeEditing = false, selectedTouchCharIndex = null) }
        if (sel is TextElement) {
          updateSelectedText { it.copy(isVertical = true, isTextBox = false, curveDegrees = 0f, pathSvgD = null) }
        } else {
          addTextPreset("Vertical Type", "VECTOR", 42f, true, "space_grotesk", isTextBox = false, isVertical = true)
        }
      }
      StudioToolMode.VERTICAL_AREA_TYPE_TOOL -> {
        val sel = _uiState.value.primarySelected
        if (sel is ShapeElement || sel is VectorPathElement) {
          attachAreaTypeToElement(sel.id, isVertical = true)
        } else if (sel is TextElement) {
          _uiState.update { it.copy(activeToolMode = StudioToolMode.SELECT, isToolsDockOpen = false, isDirectNodeEditing = false, selectedTouchCharIndex = null) }
          updateSelectedText { it.copy(isVertical = true, isTextBox = true, curveDegrees = 0f, pathSvgD = null) }
        } else {
          _uiState.update {
            it.copy(
              activeToolMode = StudioToolMode.VERTICAL_AREA_TYPE_TOOL,
              isToolsDockOpen = false,
              isDirectNodeEditing = false,
              selectedTouchCharIndex = null,
              messageBanner = "Vertical Area Type: Drag on canvas to draw a text box, or tap a shape",
            )
          }
        }
      }
      StudioToolMode.VERTICAL_TYPE_ON_PATH_TOOL -> {
        val sel = _uiState.value.primarySelected
        if (sel is ShapeElement || sel is VectorPathElement) {
          attachTypeOnPathToElement(sel.id, isVertical = true)
        } else {
          _uiState.update {
            it.copy(
              activeToolMode = StudioToolMode.VERTICAL_TYPE_ON_PATH_TOOL,
              isToolsDockOpen = false,
              isDirectNodeEditing = false,
              selectedTouchCharIndex = null,
              messageBanner = "Vertical Type on Path: Tap any shape, line, or Pen path",
            )
          }
        }
      }
      StudioToolMode.TOUCH_TYPE_TOOL -> {
        val sel = _uiState.value.primarySelected
        if (sel is TextElement) {
          _uiState.update {
            it.copy(
              activeToolMode = StudioToolMode.TOUCH_TYPE_TOOL,
              isToolsDockOpen = false,
              isDirectNodeEditing = false,
              activeContextSheet = null,
              selectedTouchCharIndex = null,
              messageBanner = "Touch Type: Tap any letter to resize, move, or rotate it",
            )
          }
        } else {
          _uiState.update {
            it.copy(
              activeToolMode = StudioToolMode.TOUCH_TYPE_TOOL,
              isToolsDockOpen = false,
              isDirectNodeEditing = false,
              activeContextSheet = null,
              selectedTouchCharIndex = null,
              messageBanner = "Touch Type: Tap a text object, then tap any letter",
            )
          }
        }
      }
      StudioToolMode.LINE_TOOL -> {
        _uiState.update { it.copy(activeToolMode = StudioToolMode.SELECT, isToolsDockOpen = false, isDirectNodeEditing = false) }
        addShape(ShapeKind.LINE, "#0F172A")
      }
      StudioToolMode.SHAPE_TOOL -> {
        _uiState.update { it.copy(activeToolMode = StudioToolMode.SELECT, isToolsDockOpen = false, isDirectNodeEditing = false) }
        addShape(ShapeKind.RECTANGLE, "#B4B4B4")
      }
      StudioToolMode.ROTATE_TOOL -> {
        val sel = _uiState.value.primarySelected
        if (sel != null) {
          updateElementPosition(
            elementId = sel.id,
            x = sel.x,
            y = sel.y,
            width = sel.width,
            height = sel.height,
            rotationDeg = (sel.rotationDeg + 15f) % 360f,
            opacity = sel.opacity,
          )
        } else {
          _uiState.update { it.copy(messageBanner = "Select an element on the artboard to rotate") }
        }
      }
      StudioToolMode.REFLECT_TOOL -> {
        val sel = _uiState.value.selectedElements
        if (sel.isNotEmpty()) {
          _uiState.update {
            it.copy(
              activeToolMode = StudioToolMode.SELECT,
              isToolsDockOpen = false,
              isDirectNodeEditing = false,
              activeContextSheet = ContextSheet.REFLECT,
            )
          }
        } else {
          _uiState.update { it.copy(messageBanner = "Select an element on the artboard to reflect") }
        }
      }
      StudioToolMode.STICKY_NOTE -> {
        _uiState.update { it.copy(activeToolMode = StudioToolMode.SELECT, isToolsDockOpen = false, isDirectNodeEditing = false) }
        addStickyNote()
      }
      StudioToolMode.GRADIENT_TOOL -> {
        ensureGradientInitializedOnSelected()
        val sel = _uiState.value.primarySelected
        val isSupported =
          sel is ShapeElement ||
            sel is VectorPathElement ||
            sel is TextElement ||
            sel is VectorIconElement ||
            sel is DrawStrokeElement
        _uiState.update {
          it.copy(
            activeToolMode = mode,
            shapeEditSubTool = StudioToolMode.GRADIENT_TOOL,
            isToolsDockOpen = false,
            isDirectNodeEditing = false,
            selectedVectorNodeIndex = null,
            selectedVectorNodeIndices = emptySet(),
            activeContextSheet = null,
            selectedGradientStopIndex = 0,
            messageBanner = if (isSupported) null else "Select a shape, path, icon, brush, or text to apply gradient",
          )
        }
      }
      StudioToolMode.FILL_TOOL -> {
        val sel = _uiState.value.primarySelected
        if (sel != null) {
          _uiState.update {
            it.copy(
              isToolsDockOpen = false,
              activeContextSheet = if (sel is DrawStrokeElement) ContextSheet.STROKE_COLOR else ContextSheet.COLOR,
            )
          }
        } else {
          _uiState.update { it.copy(activeToolMode = mode) }
        }
      }
      StudioToolMode.RULER_TOOL -> {
        toggleGrid()
      }
      StudioToolMode.HAND_PAN -> {
        _uiState.update {
          it.copy(
            activeToolMode = mode,
            activeBrush = null,
            isEraserActive = false,
            isDirectNodeEditing = false,
            selectedIds = emptySet(),
            messageBanner = "Hand tool: Drag with 1 finger to pan, pinch with 2 fingers to zoom",
          )
        }
      }
      StudioToolMode.TABLE_TOOL -> {
        _uiState.update { it.copy(activeToolMode = StudioToolMode.SELECT, isToolsDockOpen = false, isDirectNodeEditing = false) }
        addTable(3, 3)
      }
      StudioToolMode.MAGIC_WAND -> {
        val current = _uiState.value.primarySelected
        if (current != null) {
          val targetHex = elementPrimaryHex(current)
          val pageElements = _uiState.value.design?.activePage?.elements.orEmpty().filter { it.isVisible }
          val matchedIds =
            if (targetHex != null) {
              pageElements.filter { el ->
                val hex = elementPrimaryHex(el)
                hex != null && colorDistance(targetHex, hex) <= 55.0
              }.map { it.id }.toSet()
            } else {
              pageElements.filter { it::class == current::class }.map { it.id }.toSet()
            }
          _uiState.update {
            it.copy(
              activeToolMode = mode,
              activeBrush = null,
              isEraserActive = false,
              isDirectNodeEditing = false,
              isToolsDockOpen = false,
              selectedIds = matchedIds.ifEmpty { setOf(current.id) },
              multiSelectMode = matchedIds.size > 1,
              messageBanner = "Magic Wand selected ${matchedIds.size.coerceAtLeast(1)} similar object(s)",
            )
          }
        } else {
          _uiState.update {
            it.copy(
              activeToolMode = mode,
              activeBrush = null,
              isEraserActive = false,
              isDirectNodeEditing = false,
              isToolsDockOpen = false,
              messageBanner = "Magic Wand: Tap any object to select all similar colors",
            )
          }
        }
      }
      StudioToolMode.WIDTH_TOOL -> {
        val sel = _uiState.value.primarySelected
        val keepWarpSheet = sel is VectorPathElement || (sel is ShapeElement && !sel.isFrame)
        _uiState.update {
          it.copy(
            activeToolMode = mode,
            activeBrush = null,
            isEraserActive = false,
            isDirectNodeEditing = false,
            isToolsDockOpen = false,
            activeContextSheet = if (keepWarpSheet) ContextSheet.WARP else it.activeContextSheet,
            messageBanner =
              if (sel == null) "Width: Select a line or stroke to widen/narrow locally"
              else "Width: Drag across the stroke edge to widen or pinch narrower",
          )
        }
      }
      StudioToolMode.WARP_TOOL,
      StudioToolMode.TWIRL_TOOL,
      StudioToolMode.PUCKER_TOOL,
      StudioToolMode.BLOAT_TOOL,
      StudioToolMode.SCALLOP_TOOL,
      StudioToolMode.CRYSTALLIZE_TOOL,
      StudioToolMode.WRINKLE_TOOL -> {
        val sel = _uiState.value.primarySelected
        val keepWarpSheet = sel is VectorPathElement || (sel is ShapeElement && !sel.isFrame)
        _uiState.update {
          it.copy(
            activeToolMode = mode,
            activeBrush = null,
            isEraserActive = false,
            isDirectNodeEditing = false,
            isToolsDockOpen = false,
            activeContextSheet = if (keepWarpSheet) ContextSheet.WARP else it.activeContextSheet,
            messageBanner =
              if (sel == null) "${mode.label}: Select a shape or path first"
              else "${mode.label}: Drag or hold on the path edge • Adjust Size & options below",
          )
        }
      }
      StudioToolMode.SHAPE_BUILDER -> {
        _uiState.update { state ->
          if (state.activeToolMode == StudioToolMode.SHAPE_BUILDER) {
            state.copy(
              activeToolMode = StudioToolMode.SELECT,
              multiSelectMode = false,
              messageBanner = "Shape Builder off",
            )
          } else {
            val supportedCount =
              state.selectedElements.count { !it.isLocked && VectorPathfinderEngine.supportsElement(it) }
            state.copy(
              activeToolMode = StudioToolMode.SHAPE_BUILDER,
              shapeBuilderMode = ShapeBuilderMode.ADD,
              activeBrush = null,
              isEraserActive = false,
              isDirectNodeEditing = false,
              activeContextSheet = null,
              multiSelectMode = supportedCount < 2,
              isToolsDockOpen = false,
              messageBanner =
                if (supportedCount >= 2) "Shape Builder: Drag across regions to Add or Remove"
                else "Shape Builder: Tap overlapping shapes, then drag to Add or Remove",
            )
          }
        }
      }
      StudioToolMode.EYEDROPPER -> {
        _uiState.update {
          if (it.activeToolMode == StudioToolMode.EYEDROPPER) {
            // Tapping eyedropper again deselects it while keeping the panel and selection open
            it.copy(
              activeToolMode = if (it.eyedropperGradientTargetStopIndex != null) StudioToolMode.GRADIENT_TOOL else StudioToolMode.SELECT,
              eyedropperTargetIds = emptySet(),
              eyedropperAppliesToStroke = false,
              eyedropperGradientTargetStopIndex = null,
              messageBanner = "Eyedropper off",
            )
          } else {
            val forStroke = it.activeContextSheet == ContextSheet.STROKE_COLOR
            val forBrushColor = it.activeContextSheet == ContextSheet.BRUSH_COLOR
            val keepPanelOpen =
              it.activeContextSheet == ContextSheet.COLOR ||
                it.activeContextSheet == ContextSheet.STROKE_COLOR ||
                forBrushColor ||
                it.activeContextSheet == ContextSheet.EFFECT_COLOR ||
                it.activeContextSheet == ContextSheet.EFFECT_SECONDARY_COLOR
            it.copy(
              activeToolMode = mode,
              activeBrush = if (forBrushColor) it.activeBrush else null,
              isEraserActive = false,
              isDirectNodeEditing = false,
              activeContextSheet = if (keepPanelOpen) it.activeContextSheet else null,
              eyedropperTargetIds = it.selectedIds,
              eyedropperAppliesToStroke = forStroke,
              isToolsDockOpen = false,
              messageBanner =
                when {
                  forStroke && it.selectedIds.isNotEmpty() -> "Eyedropper: Tap or drag on image/shape to pick stroke color"
                  it.selectedIds.isNotEmpty() -> "Eyedropper: Tap or drag on image/shape to pick fill color"
                  else -> "Eyedropper: Tap or drag anywhere to sample color"
                },
            )
          }
        }
      }
    }
  }

  /** Called when the user picks any Studio Tool from inside the selected Shape/Path Edit panel. */
  fun selectShapeEditTool(mode: StudioToolMode) {
    _uiState.update { it.copy(shapeEditSubTool = mode) }
    when (mode) {
      StudioToolMode.SELECT -> {
        _uiState.update {
          it.copy(
            activeToolMode = StudioToolMode.SELECT,
            isDirectNodeEditing = false,
            selectedVectorNodeIndex = null,
            selectedVectorNodeIndices = emptySet(),
          )
        }
      }
      StudioToolMode.DIRECT_SELECT -> {
        val primary = _uiState.value.primarySelected
        if (primary is ShapeElement) {
          convertSelectedShapeToEditablePath()
        } else if (primary is VectorPathElement) {
          val flatCount = CompoundPathEditorHelper.getFlatNodes(primary).size
          _uiState.update {
            val validMulti = it.selectedVectorNodeIndices.filter { idx -> idx in 0 until flatCount }.toSet()
            val nextIdx =
              it.selectedVectorNodeIndex?.takeIf { idx -> idx in 0 until flatCount }
                ?: validMulti.lastOrNull()
                ?: 0.takeIf { _ -> flatCount > 0 }
            it.copy(
              activeToolMode = StudioToolMode.DIRECT_SELECT,
              isDirectNodeEditing = true,
              selectedVectorNodeIndex = nextIdx,
              selectedVectorNodeIndices = if (validMulti.isNotEmpty()) validMulti else setOfNotNull(nextIdx),
            )
          }
        }
      }
      StudioToolMode.PEN -> {
        val primary = _uiState.value.primarySelected
        if (primary is ShapeElement) {
          convertSelectedShapeToEditablePath()
        } else if (primary is VectorPathElement) {
          _uiState.update { it.copy(isDirectNodeEditing = true, activeToolMode = StudioToolMode.DIRECT_SELECT) }
        } else {
          selectStudioTool(StudioToolMode.PEN)
        }
      }
      StudioToolMode.CURVATURE -> {
        selectStudioTool(StudioToolMode.CURVATURE)
      }
      StudioToolMode.GRADIENT_TOOL -> {
        ensureGradientInitializedOnSelected()
        _uiState.update {
          it.copy(
            activeToolMode = StudioToolMode.GRADIENT_TOOL,
            shapeEditSubTool = StudioToolMode.GRADIENT_TOOL,
            isDirectNodeEditing = false,
            selectedVectorNodeIndex = null,
            selectedVectorNodeIndices = emptySet(),
            activeContextSheet = null,
            selectedGradientStopIndex = 0,
          )
        }
      }
      StudioToolMode.FILL_TOOL -> {
        val sel = _uiState.value.primarySelected
        if (sel is VectorPathElement && sel.fillColorHex == null) {
          updateSelectedVectorPath { it.copy(isClosed = true, fillColorHex = "#4F46E5") }
        }
      }
      StudioToolMode.ROTATE_TOOL -> {
        val sel = _uiState.value.primarySelected ?: return
        updateElementPosition(
          elementId = sel.id,
          x = sel.x,
          y = sel.y,
          width = sel.width,
          height = sel.height,
          rotationDeg = (sel.rotationDeg + 15f) % 360f,
          opacity = sel.opacity,
        )
      }
      StudioToolMode.TEXT_TOOL -> Unit
      else -> selectStudioTool(mode)
    }
  }

  fun openContextSheet(sheet: ContextSheet?, forceOpen: Boolean = false) {
    _uiState.update { state ->
      val nextSheet =
        when {
          sheet == null -> null
          forceOpen -> sheet
          state.activeContextSheet == sheet -> null
          else -> sheet
        }
      val wasWarpOpen = state.activeContextSheet == ContextSheet.WARP
      val nextToolMode =
        when {
          nextSheet == ContextSheet.WARP && !state.activeToolMode.isWarpFamilyTool -> StudioToolMode.WARP_TOOL
          wasWarpOpen && nextSheet != ContextSheet.WARP && state.activeToolMode.isWarpFamilyTool -> StudioToolMode.SELECT
          else -> state.activeToolMode
        }
      state.copy(
        activeContextSheet = nextSheet,
        activeToolMode = nextToolMode,
        isDirectNodeEditing = if (nextSheet == ContextSheet.WARP) false else state.isDirectNodeEditing,
        isToolsDockOpen = false,
        isBrushOptionsOpen = false,
      )
    }
  }

  fun setBrushOptionsOpen(open: Boolean) {
    _uiState.update {
      if (open && it.isEraserActive) {
        val restoreBrush = it.activeBrush ?: it.lastCustomBrush
        it.copy(
          activeToolMode = StudioToolMode.PAINT_BRUSH,
          activeBrush = restoreBrush,
          isEraserActive = false,
          isBrushOptionsOpen = true,
          selectedIds = emptySet(),
          activeContextSheet = null,
          isToolPanelOpen = false,
        )
      } else {
        it.copy(
          isBrushOptionsOpen = open,
          activeContextSheet = null,
          isToolPanelOpen = false,
        )
      }
    }
  }

  fun closeBrushOptions() {
    _uiState.update { state ->
      val restoredBrush =
        if (!state.isEraserActive) state.activeBrush ?: state.lastCustomBrush
        else state.activeBrush
      state.copy(
        isBrushOptionsOpen = false,
        activeBrush = restoredBrush,
        activeToolMode =
          when {
            state.isEraserActive -> StudioToolMode.ERASER
            restoredBrush != null && state.activeToolMode != StudioToolMode.PENCIL -> StudioToolMode.PAINT_BRUSH
            else -> state.activeToolMode
          },
      )
    }
  }

  fun resetActiveBrush() {
    _uiState.update { state ->
      val currentBrush = state.activeBrush ?: state.lastCustomBrush
      val isAlreadyPresetDefault =
        abs(state.brushNibAngleDeg - currentBrush.defaultNibAngleDeg) < 0.5f &&
          abs(state.brushNibRoundnessPct - currentBrush.defaultNibRoundnessPct) < 0.5f &&
          abs(state.brushStrokeWidthPx - 16f) < 0.5f
      val targetBrush = if (isAlreadyPresetDefault) BrushKind.MARKER else currentBrush
      val defaultAngle = targetBrush.defaultNibAngleDeg
      val defaultRoundness = targetBrush.defaultNibRoundnessPct
      val defaultWidth = 16f
      state.copy(
        activeToolMode = StudioToolMode.PAINT_BRUSH,
        activeBrush = targetBrush,
        activeCustomBrushId = null,
        lastCustomBrush = targetBrush,
        hasCustomizedBrush = !isAlreadyPresetDefault,
        isEraserActive = false,
        brushNibAngleDeg = defaultAngle,
        brushNibRoundnessPct = defaultRoundness,
        brushStrokeWidthPx = defaultWidth,
        savedPaintBrushNibAngleDeg = defaultAngle,
        savedPaintBrushNibRoundnessPct = defaultRoundness,
        savedPaintBrushWidthPx = defaultWidth,
        selectedIds = emptySet(),
        activeContextSheet = null,
      )
    }
  }

  fun setDrawBrush(brush: BrushKind?) {
    _uiState.update {
      val nextAngle = brush?.defaultNibAngleDeg ?: it.brushNibAngleDeg
      val nextRoundness = brush?.defaultNibRoundnessPct ?: it.brushNibRoundnessPct
      val resolvedBrush = brush ?: it.lastCustomBrush
      it.copy(
        activeToolMode = if (it.activeToolMode == StudioToolMode.PENCIL) StudioToolMode.PENCIL else StudioToolMode.PAINT_BRUSH,
        activeBrush = brush,
        activeCustomBrushId = null,
        lastCustomBrush = resolvedBrush,
        hasCustomizedBrush = brush != null || it.hasCustomizedBrush,
        brushNibAngleDeg = nextAngle,
        brushNibRoundnessPct = nextRoundness,
        savedPaintBrushNibAngleDeg = nextAngle,
        savedPaintBrushNibRoundnessPct = nextRoundness,
        isEraserActive = false,
        selectedIds = emptySet(),
        activeContextSheet = null,
        isToolPanelOpen = false,
      )
    }
  }

  fun setBrushNibAngle(angleDeg: Float) {
    val clamped = angleDeg.coerceIn(-180f, 180f)
    _uiState.update {
      val activeOrLast = it.activeBrush ?: it.lastCustomBrush
      it.copy(
        activeToolMode = if (it.activeToolMode == StudioToolMode.PENCIL) StudioToolMode.PENCIL else StudioToolMode.PAINT_BRUSH,
        activeBrush = activeOrLast,
        lastCustomBrush = activeOrLast,
        hasCustomizedBrush = true,
        isEraserActive = false,
        brushNibAngleDeg = clamped,
        savedPaintBrushNibAngleDeg = clamped,
      )
    }
  }

  fun setBrushNibRoundness(roundnessPct: Float) {
    val clamped = roundnessPct.coerceIn(1f, 100f)
    _uiState.update {
      val activeOrLast = it.activeBrush ?: it.lastCustomBrush
      it.copy(
        activeToolMode = if (it.activeToolMode == StudioToolMode.PENCIL) StudioToolMode.PENCIL else StudioToolMode.PAINT_BRUSH,
        activeBrush = activeOrLast,
        lastCustomBrush = activeOrLast,
        hasCustomizedBrush = true,
        isEraserActive = false,
        brushNibRoundnessPct = clamped,
        savedPaintBrushNibRoundnessPct = clamped,
      )
    }
  }

  fun setEraserMode(enabled: Boolean) {
    _uiState.update {
      if (enabled) {
        it.copy(
          activeToolMode = StudioToolMode.ERASER,
          activeBrush = null,
          activeCustomBrushId = null,
          isEraserActive = true,
          isBrushOptionsOpen = false,
          selectedIds = emptySet(),
          activeContextSheet = null,
          isToolPanelOpen = false,
        )
      } else {
        it.copy(
          activeToolMode = StudioToolMode.PAINT_BRUSH,
          activeBrush = it.lastCustomBrush,
          isEraserActive = false,
          selectedIds = emptySet(),
          activeContextSheet = null,
          isToolPanelOpen = false,
        )
      }
    }
  }

  fun setBrushColor(hex: String) {
    val state = _uiState.value
    _uiState.update { it.copy(brushColorHex = hex) }
    if (state.isPencilMode && state.selectedIds.isNotEmpty()) {
      commitMutation { doc ->
        doc.updateActivePage { page ->
          page.copy(
            elements = page.elements.map { el ->
              if (el.id in state.selectedIds && el is VectorPathElement && !el.isLocked) {
                el.copy(
                  strokeColorHex = hex,
                  strokeWidthDp = if (el.strokeWidthDp <= 0f) state.brushStrokeWidthPx.coerceAtLeast(1f) else el.strokeWidthDp,
                )
              } else el
            }
          )
        }
      }
    }
  }

  fun setBrushWidth(widthPx: Float) {
    val state = _uiState.value
    val maxW = if (state.activeCustomBrushId != null) 1600f else 100f
    val clamped = widthPx.coerceIn(1f, maxW)
    _uiState.update {
      val isPaintBrushContext =
        !it.isVectorDraftingMode &&
          it.activeToolMode != StudioToolMode.PENCIL &&
          (it.activeToolMode == StudioToolMode.PAINT_BRUSH || it.isBrushOptionsOpen || it.activeBrush != null)
      if (isPaintBrushContext) {
        it.copy(
          brushStrokeWidthPx = clamped,
          savedPaintBrushWidthPx = clamped,
          hasCustomizedBrush = true,
        )
      } else {
        it.copy(brushStrokeWidthPx = clamped)
      }
    }
    if (state.isPencilMode && state.selectedIds.isNotEmpty()) {
      commitMutation { doc ->
        doc.updateActivePage { page ->
          page.copy(
            elements = page.elements.map { el ->
              if (el.id in state.selectedIds && el is VectorPathElement && !el.isLocked) {
                el.copy(strokeWidthDp = clamped)
              } else el
            }
          )
        }
      }
    }
  }

  /**
   * Illustrator-style Create Outlines: replaces selected TextElement(s) with individual filled
   * VectorPathElement glyph objects so every letter can be moved, styled, or edited independently.
   */
  fun createOutlinesFromSelectedText(): Int {
    val ctx = appContext ?: return 0
    val selectedTexts = _uiState.value.selectedElements.filterIsInstance<TextElement>().filter { !it.isLocked }
    if (selectedTexts.isEmpty()) return 0

    val removeIds = mutableSetOf<String>()
    val replacementsByTextId = mutableMapOf<String, List<VectorPathElement>>()
    var totalGlyphs = 0
    selectedTexts.forEach { textEl ->
      val glyphs = TextMetricsHelper.createOutlinesForText(ctx, textEl)
      if (glyphs.isNotEmpty()) {
        removeIds.add(textEl.id)
        replacementsByTextId[textEl.id] = glyphs
        totalGlyphs += glyphs.size
      }
    }
    if (totalGlyphs == 0) return 0

    val createdIds = replacementsByTextId.values.flatten().map { it.id }.toSet()
    commitMutation { doc ->
      doc.updateActivePage { page ->
        val nextElements = mutableListOf<CanvasElement>()
        page.elements.forEach { el ->
          val glyphs = replacementsByTextId[el.id]
          if (glyphs != null) {
            nextElements.addAll(glyphs)
          } else if (el.id !in removeIds) {
            nextElements.add(el)
          }
        }
        page.copy(elements = nextElements)
      }
    }
    _uiState.update {
      it.copy(
        selectedIds = createdIds,
        activeContextSheet = null,
        messageBanner = "Created $totalGlyphs letter outlines",
      )
    }
    return totalGlyphs
  }

  /**
   * Converts selected [DrawStrokeElement](s) into visually identical normalized compound
   * [VectorPathElement] shapes preserving exact tight bounds, rotation, flips, opacity,
   * blend mode, solid color, and gradient fills.
   */
  fun createOutlinesFromSelectedBrush(): Int {
    val selectedStrokes =
      _uiState.value.selectedElements.filterIsInstance<DrawStrokeElement>().filter { !it.isLocked }
    if (selectedStrokes.isEmpty()) return 0

    val replacements = mutableMapOf<String, VectorPathElement>()
    selectedStrokes.forEach { stroke ->
      val outlined = com.example.model.BrushOutlineConverter.createOutlineFromStroke(stroke)
      if (outlined != null) {
        replacements[stroke.id] = outlined
      }
    }
    if (replacements.isEmpty()) return 0

    val createdIds = replacements.values.map { it.id }.toSet()
    commitMutation { doc ->
      doc.updateActivePage { page ->
        val nextElements =
          page.elements.map { el ->
            replacements[el.id] ?: el
          }
        page.copy(elements = nextElements)
      }
    }
    _uiState.update {
      it.copy(
        selectedIds = createdIds,
        activeContextSheet = null,
        messageBanner =
          if (replacements.size == 1) "Created brush outline"
          else "Created ${replacements.size} brush outlines",
      )
    }
    return replacements.size
  }

  /**
   * Attaches Illustrator-style Type on a Path directly onto the contour of ANY tapped
   * [ShapeElement] (line, rectangle, rounded rect, circle, polygon, star) or [VectorPathElement]
   * (Pen curve, open/closed vector path). Replaces the source shape/path cleanly just like Illustrator.
   */
  fun attachTypeOnPathToElement(targetId: String, isVertical: Boolean): String? {
    val doc = _uiState.value.design ?: return null
    val target = doc.activePage.elements.firstOrNull { it.id == targetId } ?: return null
    val pathInfo = com.example.model.TextPathAndTouchHelper.extractNormalizedPath(target) ?: return null
    val (svgD, isClosed) = pathInfo
    val defaultFontSize = (kotlin.math.min(target.width, target.height) * 0.16f).coerceIn(24f, 52f)
    val defaultText =
      if (isVertical) "VECTOR"
      else if (isClosed) "Type on a Path • Type on a Path"
      else "Type on a Path"
    val pathTextEl =
      TextElement(
        id = newId(),
        name = if (isVertical) "Vertical Type on Path" else "Type on a Path",
        x = target.x,
        y = target.y,
        width = target.width.coerceAtLeast(48f),
        height = target.height.coerceAtLeast(48f),
        rotationDeg = target.rotationDeg,
        opacity = target.opacity,
        blendMode = target.blendMode,
        isLocked = false,
        isVisible = true,
        text = defaultText,
        fontFamilyKey = "space_grotesk",
        fontSizeSp = if (target is ShapeElement && (target.shapeKind == ShapeKind.LINE || target.shapeKind == ShapeKind.DASHED_LINE || target.shapeKind == ShapeKind.DOTTED_LINE)) 38f else defaultFontSize,
        colorHex = "#0F172A",
        isBold = true,
        textAlign = if (isClosed) CanvasTextAlign.LEFT else CanvasTextAlign.CENTER,
        isTextBox = false,
        isVertical = isVertical,
        pathSvgD = svgD,
        pathStartOffsetFraction = 0f,
        isPathClosed = isClosed,
      )
    commitMutation { d ->
      d.updateActivePage { page ->
        val updated = page.elements.map { if (it.id == targetId) pathTextEl else it }
        page.copy(elements = updated)
      }
    }
    _uiState.update {
      it.copy(
        selectedIds = setOf(pathTextEl.id),
        activeToolMode = StudioToolMode.SELECT,
        activeContextSheet = null,
        selectedTouchCharIndex = null,
        messageBanner = "Double-tap the path text to edit",
      )
    }
    return pathTextEl.id
  }

  /**
   * Converts any tapped [ShapeElement] or [VectorPathElement] into an Area Type box bounded by that shape.
   */
  fun attachAreaTypeToElement(targetId: String, isVertical: Boolean): TextElement? {
    val doc = _uiState.value.design ?: return null
    val target = doc.activePage.elements.firstOrNull { it.id == targetId } ?: return null
    val pathInfo = com.example.model.TextPathAndTouchHelper.extractNormalizedPath(target)
    val areaTextEl =
      TextElement(
        id = newId(),
        name = if (isVertical) "Vertical Area Type" else "Area Type",
        x = target.x,
        y = target.y,
        width = target.width.coerceAtLeast(80f),
        height = target.height.coerceAtLeast(60f),
        rotationDeg = target.rotationDeg,
        opacity = target.opacity,
        blendMode = target.blendMode,
        text = "",
        fontFamilyKey = "space_grotesk",
        fontSizeSp = (kotlin.math.min(target.width, target.height) * 0.14f).coerceIn(18f, 36f),
        colorHex = "#0F172A",
        textAlign = CanvasTextAlign.CENTER,
        verticalAnchor = com.example.model.TextVerticalAnchor.MIDDLE,
        isTextBox = true,
        isVertical = isVertical,
        pathSvgD = pathInfo?.first,
        isPathClosed = pathInfo?.second ?: true,
      )
    commitMutation { d ->
      d.updateActivePage { page ->
        val updated = page.elements.map { if (it.id == targetId) areaTextEl else it }
        page.copy(elements = updated)
      }
    }
    _uiState.update {
      it.copy(
        selectedIds = setOf(areaTextEl.id),
        activeToolMode = StudioToolMode.SELECT,
        isToolsDockOpen = false,
        isDirectNodeEditing = false,
        activeContextSheet = null,
        selectedTouchCharIndex = null,
        messageBanner = null,
      )
    }
    return areaTextEl
  }

  /**
   * Creates a bounded Area Type box directly from a 1-finger canvas drag (or tap) and selects it
   * so inline text editing can begin immediately inside the dragged frame.
   */
  fun createAreaTypeBox(
    x: Float,
    y: Float,
    width: Float,
    height: Float,
    isVertical: Boolean,
  ): TextElement? {
    if (_uiState.value.design == null) return null
    val boxW = width.coerceAtLeast(96f)
    val boxH = height.coerceAtLeast(56f)
    val areaTextEl =
      TextElement(
        id = newId(),
        name = if (isVertical) "Vertical Area Type" else "Area Type",
        x = x,
        y = y,
        width = boxW,
        height = boxH,
        text = "",
        fontFamilyKey = "space_grotesk",
        fontSizeSp = (kotlin.math.min(boxW, boxH) * 0.16f).coerceIn(18f, 38f),
        colorHex = "#0F172A",
        textAlign = CanvasTextAlign.LEFT,
        verticalAnchor = com.example.model.TextVerticalAnchor.TOP,
        isTextBox = true,
        isVertical = isVertical,
      )
    commitMutation { d ->
      d.updateActivePage { page ->
        page.copy(elements = page.elements + areaTextEl)
      }
    }
    _uiState.update {
      it.copy(
        selectedIds = setOf(areaTextEl.id),
        activeToolMode = StudioToolMode.SELECT,
        isToolsDockOpen = false,
        isDirectNodeEditing = false,
        activeContextSheet = null,
        selectedTouchCharIndex = null,
        messageBanner = null,
      )
    }
    return areaTextEl
  }

  fun selectTouchChar(charIndex: Int?) {
    _uiState.update { it.copy(selectedTouchCharIndex = charIndex) }
  }

  fun updateTouchCharTransformLive(
    elementId: String,
    charIndex: Int,
    transform: com.example.model.CharTransform,
  ) {
    updateSingleElementLive(elementId) { el ->
      if (el is TextElement) {
        val nextMap = el.charTransforms.toMutableMap()
        if (transform.isIdentity) nextMap.remove(charIndex) else nextMap[charIndex] = transform
        el.copy(charTransforms = nextMap)
      } else el
    }
  }

  fun updateTouchCharTransform(
    elementId: String,
    charIndex: Int,
    transform: com.example.model.CharTransform,
  ) {
    commitMutation { doc ->
      doc.updateActivePage { page ->
        page.copy(
          elements =
            page.elements.map { el ->
              if (el.id == elementId && el is TextElement) {
                val nextMap = el.charTransforms.toMutableMap()
                if (transform.isIdentity) nextMap.remove(charIndex) else nextMap[charIndex] = transform
                el.copy(charTransforms = nextMap)
              } else el
            }
        )
      }
    }
  }

  fun resetTouchCharTransform(elementId: String, charIndex: Int) {
    updateTouchCharTransform(elementId, charIndex, com.example.model.CharTransform())
  }

  fun exitTouchTypeMode() {
    _uiState.update {
      it.copy(
        activeToolMode = StudioToolMode.SELECT,
        selectedTouchCharIndex = null,
      )
    }
  }

  fun toggleMultiSelectMode(force: Boolean? = null) {
    _uiState.update {
      val next = force ?: !it.multiSelectMode
      val isDirectAnchorMode =
        it.activeToolMode == StudioToolMode.DIRECT_SELECT &&
          it.primarySelected is VectorPathElement
      it.copy(
        multiSelectMode = next,
        activeContextSheet = null,
        messageBanner =
          when {
            !next -> "Select multiple off"
            isDirectAnchorMode -> "Select multiple active: Tap anchor points to add or remove"
            else -> "Select multiple active: Tap shapes to select"
          },
      )
    }
  }

  fun toggleGrid() {
    _uiState.update { it.copy(showGrid = !it.showGrid) }
  }

  fun toggleSnapToGuides() {
    _uiState.update { it.copy(snapToGuides = !it.snapToGuides) }
  }

  fun toggleQuickFlow() {
    _uiState.update { state ->
      val next = !state.isQuickFlowEnabled
      state.copy(
        isQuickFlowEnabled = next,
        activeGuides = if (next) state.activeGuides else emptyList(),
        messageBanner = if (next) "Quick Flow enabled" else "Quick Flow disabled",
      )
    }
  }

  fun toggleHighContrastGuides() {
    _uiState.update { it.copy(highContrastGuides = !it.highContrastGuides) }
  }

  fun setZoomScale(scale: Float) {
    val clamped = scale.coerceIn(0.15f, 40.0f)
    _uiState.update {
      it.copy(zoomScale = clamped)
    }
  }

  fun setZoomAndPan(scale: Float, pan: Offset) {
    val clamped = scale.coerceIn(0.15f, 40.0f)
    _uiState.update {
      it.copy(
        zoomScale = clamped,
        panOffset = pan,
      )
    }
  }

  fun requestFitToScreen() {
    _uiState.update { it.copy(zoomScale = 1f, panOffset = Offset.Zero) }
  }

  fun selectElement(elementId: String, additive: Boolean = false) {
    val doc = _uiState.value.design ?: return
    val elements = doc.activePage.elements
    val clicked = elements.firstOrNull { it.id == elementId } ?: return
    val currentState = _uiState.value

    // Eyedropper mode fallback: apply solid sampled color only (never copy gradient)
    if (currentState.activeToolMode == StudioToolMode.EYEDROPPER) {
      val appearance = sampleAppearance(clicked)
      val sampledHex =
        if (currentState.eyedropperAppliesToStroke && appearance.hasStrokeInfo && appearance.strokeWidthDp > 0.1f) {
          appearance.strokeColorHex
        } else {
          appearance.gradientStopsHex.firstOrNull()
            ?: appearance.fillColorHex
            ?: elementPrimaryHex(clicked)
        }
      if (!sampledHex.isNullOrBlank()) {
        applyEyedropperSampledHex(sampledHex)
      } else {
        _uiState.update {
          it.copy(
            activeToolMode = StudioToolMode.SELECT,
            eyedropperTargetIds = emptySet(),
            eyedropperAppliesToStroke = false,
            messageBanner = "No color found at that spot",
          )
        }
      }
      return
    }

    // Magic Wand mode: select all visible elements matching similar fill color (or same element type)
    if (currentState.activeToolMode == StudioToolMode.MAGIC_WAND) {
      val targetHex = elementPrimaryHex(clicked)
      val matchedIds =
        if (targetHex != null) {
          elements.filter { el ->
            el.isVisible && elementPrimaryHex(el)?.let { colorDistance(targetHex, it) <= 55.0 } == true
          }.map { it.id }.toSet()
        } else {
          elements.filter { it.isVisible && it::class == clicked::class }.map { it.id }.toSet()
        }
      _uiState.update {
        it.copy(
          selectedIds = matchedIds.ifEmpty { setOf(elementId) },
          multiSelectMode = matchedIds.size > 1,
          activeToolMode = StudioToolMode.SELECT,
          isToolsDockOpen = false,
          messageBanner = "Magic Wand selected ${matchedIds.size.coerceAtLeast(1)} similar object(s)",
        )
      }
      return
    }

    if (_uiState.value.activeToolMode == StudioToolMode.DIRECT_SELECT && !additive) {
      if (clicked is ShapeElement && !clicked.isLocked && !clicked.isFrame) {
        convertShapeToEditablePath(clicked.id, StudioToolMode.DIRECT_SELECT)
        return
      }
      if (clicked is VectorPathElement && !clicked.isLocked) {
        val currentState = _uiState.value
        if (currentState.multiSelectMode && elementId in currentState.selectedIds) {
          return
        }
        val hasNodes = CompoundPathEditorHelper.getFlatNodes(clicked).isNotEmpty()
        val initialNode = 0.takeIf { hasNodes }
        _uiState.update { state ->
          state.copy(
            selectedIds = setOf(elementId),
            multiSelectMode = false,
            isToolPanelOpen = false,
            isToolsDockOpen = false,
            isDirectNodeEditing = true,
            selectedVectorNodeIndex = initialNode,
            selectedVectorNodeIndices = setOfNotNull(initialNode),
            activeTextSelection = null,
          )
        }
        return
      }
    }

    _uiState.update { state ->
      val shouldAdd = additive || state.multiSelectMode
      val groupIds =
        if (!shouldAdd && !clicked.groupId.isNullOrBlank()) {
          elements.filter { it.groupId == clicked.groupId && it.isVisible }.map { it.id }.toSet()
        } else {
          setOf(elementId)
        }
      val nextIds =
        if (shouldAdd) {
          if (elementId in state.selectedIds) state.selectedIds - elementId
          else state.selectedIds + elementId
        } else {
          groupIds
        }
      val inShapeBuilder = state.activeToolMode == StudioToolMode.SHAPE_BUILDER
      val directNodeIdx =
        if (state.activeToolMode == StudioToolMode.DIRECT_SELECT &&
          clicked is VectorPathElement &&
          CompoundPathEditorHelper.getFlatNodes(clicked).isNotEmpty()
        ) 0 else null
      state.copy(
        selectedIds = nextIds,
        isToolPanelOpen = false,
        isToolsDockOpen = false,
        activeToolMode = state.activeToolMode,
        isDirectNodeEditing =
          state.activeToolMode == StudioToolMode.DIRECT_SELECT &&
            clicked is VectorPathElement,
        selectedVectorNodeIndex = directNodeIdx,
        selectedVectorNodeIndices = setOfNotNull(directNodeIdx),
        activeTextSelection =
          if (state.activeTextSelection?.elementId in nextIds && nextIds.size == 1) state.activeTextSelection
          else null,
        activeContextSheet =
          when {
            inShapeBuilder -> null
            nextIds.isEmpty() -> null
            else -> state.activeContextSheet
          },
      )
    }
  }

  fun selectElementsByMarquee(elementIds: Set<String>) {
    val doc = _uiState.value.design ?: return
    val visibleIds =
      doc.activePage.elements
        .filter { it.id in elementIds && it.isVisible && !it.isLocked }
        .map { it.id }
        .toSet()
    _uiState.update {
      it.copy(
        selectedIds = visibleIds,
        multiSelectMode = visibleIds.size > 1,
        isToolPanelOpen = false,
        isToolsDockOpen = false,
        isDirectNodeEditing = false,
        selectedVectorNodeIndex = null,
        selectedVectorNodeIndices = emptySet(),
        activeContextSheet = null,
      )
    }
  }

  fun swapSelectedFillAndStroke() {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    var changed = false
    commitMutation { doc ->
      doc.updateActivePage { page ->
        page.copy(
          elements = page.elements.map { el ->
            if (el.id !in ids || el.isLocked) el
            else when (el) {
              is ShapeElement -> {
                changed = true
                val oldFill = el.fillColorHex
                val oldStroke = el.strokeColorHex
                val nextStrokeWidth = if (el.strokeWidthDp <= 0f) 4f else el.strokeWidthDp
                el.copy(
                  fillColorHex = oldStroke,
                  gradientHexEnd = null,
                  gradientStopsHex = emptyList(),
                  strokeColorHex = oldFill,
                  strokeWidthDp = nextStrokeWidth,
                )
              }
              is VectorPathElement -> {
                changed = true
                val hasVisibleStroke = el.strokeWidthDp > 0f
                val oldFill = el.fillColorHex
                val oldStroke = if (hasVisibleStroke) el.strokeColorHex else null
                val nextStrokeWidth = if (oldFill != null) (if (el.strokeWidthDp <= 0f) 4f else el.strokeWidthDp) else 0f
                el.copy(
                  fillColorHex = oldStroke,
                  gradientHexEnd = null,
                  gradientStopsHex = emptyList(),
                  gradientStops = emptyList(),
                  gradientPoints = emptyList(),
                  gradientVector = emptyList(),
                  strokeColorHex = oldFill ?: el.strokeColorHex,
                  strokeWidthDp = nextStrokeWidth,
                )
              }
              else -> el
            }
          }
        )
      }
    }
    _uiState.update {
      it.copy(
        messageBanner =
          if (changed) "Swapped Fill & Stroke"
          else "Swap Fill/Stroke works on shapes and vector paths"
      )
    }
  }

  fun clearSelectedFillOrStroke(clearStroke: Boolean) {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) {
      _uiState.update { it.copy(messageBanner = "Select a shape or path first") }
      return
    }
    commitMutation { doc ->
      doc.updateActivePage { page ->
        page.copy(
          elements = page.elements.map { el ->
            if (el.id !in ids || el.isLocked) el
            else when (el) {
              is ShapeElement ->
                if (clearStroke) el.copy(strokeWidthDp = 0f)
                else el.copy(
                  fillColorHex = "#00000000",
                  gradientHexEnd = null,
                  gradientStopsHex = emptyList(),
                  gradientStops = emptyList(),
                  gradientVector = emptyList(),
                  gradientType = "linear",
                  gradientPoints = emptyList(),
                  isRadialGradient = false,
                  strokeWidthDp = if (el.strokeWidthDp <= 0f) 3f else el.strokeWidthDp,
                )
              is VectorPathElement ->
                if (clearStroke) el.copy(strokeWidthDp = 0f)
                else el.copy(
                  fillColorHex = null,
                  gradientHexEnd = null,
                  gradientStopsHex = emptyList(),
                  gradientStops = emptyList(),
                  gradientVector = emptyList(),
                  gradientType = "linear",
                  gradientPoints = emptyList(),
                  isRadialGradient = false,
                  strokeWidthDp = if (el.strokeWidthDp <= 0f) 3f else el.strokeWidthDp,
                )
              else -> el
            }
          }
        )
      }
    }
  }

  fun applyDefaultFillAndStroke() {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) {
      _uiState.update { it.copy(brushColorHex = "#0F172A", messageBanner = "Default White Fill / Black Stroke") }
      return
    }
    commitMutation { doc ->
      doc.updateActivePage { page ->
        page.copy(
          elements = page.elements.map { el ->
            if (el.id !in ids || el.isLocked) el
            else when (el) {
              is ShapeElement ->
                el.copy(
                  fillColorHex = "#FFFFFF",
                  gradientHexEnd = null,
                  gradientStopsHex = emptyList(),
                  gradientStops = emptyList(),
                  gradientVector = emptyList(),
                  gradientType = "linear",
                  gradientPoints = emptyList(),
                  isRadialGradient = false,
                  strokeColorHex = "#0F172A",
                  strokeWidthDp = 3f,
                )
              is VectorPathElement ->
                el.copy(
                  fillColorHex = "#FFFFFF",
                  gradientHexEnd = null,
                  gradientStopsHex = emptyList(),
                  gradientStops = emptyList(),
                  gradientVector = emptyList(),
                  gradientType = "linear",
                  gradientPoints = emptyList(),
                  isRadialGradient = false,
                  strokeColorHex = "#0F172A",
                  strokeWidthDp = 3f,
                )
              else -> el
            }
          }
        )
      }
    }
  }

  fun setLiquifyBrushSize(sizeDp: Float) {
    val clamped = sizeDp.coerceIn(16f, 140f)
    _uiState.update {
      it.copy(
        liquifyBrushSizeDp = clamped,
        liquifyBrushWidthDp = clamped,
        liquifyBrushHeightDp = clamped,
      )
    }
  }

  fun setLiquifyBrushWidth(widthDp: Float) {
    val clamped = widthDp.coerceIn(16f, 140f)
    _uiState.update {
      it.copy(
        liquifyBrushWidthDp = clamped,
        liquifyBrushSizeDp = ((clamped + it.liquifyBrushHeightDp) * 0.5f).coerceIn(16f, 140f),
      )
    }
  }

  fun setLiquifyBrushHeight(heightDp: Float) {
    val clamped = heightDp.coerceIn(16f, 140f)
    _uiState.update {
      it.copy(
        liquifyBrushHeightDp = clamped,
        liquifyBrushSizeDp = ((it.liquifyBrushWidthDp + clamped) * 0.5f).coerceIn(16f, 140f),
      )
    }
  }

  fun setLiquifyBrushAngle(angleDeg: Float) {
    _uiState.update { it.copy(liquifyBrushAngleDeg = angleDeg.coerceIn(-180f, 180f)) }
  }

  fun setLiquifyIntensity(intensityPct: Float) {
    _uiState.update { it.copy(liquifyIntensityPct = intensityPct.coerceIn(10f, 100f)) }
  }

  fun setLiquifyDetail(detail: Float) {
    _uiState.update { it.copy(liquifyDetailLevel = detail.coerceIn(1f, 10f)) }
  }

  fun setLiquifyComplexity(complexity: Int) {
    _uiState.update { it.copy(liquifyComplexity = complexity.coerceIn(1, 10)) }
  }

  fun setLiquifyShowBrushSize(show: Boolean) {
    _uiState.update { it.copy(liquifyShowBrushSize = show) }
  }

  fun setLiquifyAffectAnchors(affect: Boolean) {
    _uiState.update { it.copy(liquifyAffectAnchors = affect) }
  }

  fun setLiquifyAffectInHandles(affect: Boolean) {
    _uiState.update { it.copy(liquifyAffectInHandles = affect) }
  }

  fun setLiquifyAffectOutHandles(affect: Boolean) {
    _uiState.update { it.copy(liquifyAffectOutHandles = affect) }
  }

  fun resetLiquifyOptions() {
    _uiState.update {
      it.copy(
        liquifyBrushSizeDp = 44f,
        liquifyBrushWidthDp = 44f,
        liquifyBrushHeightDp = 44f,
        liquifyBrushAngleDeg = 0f,
        liquifyIntensityPct = 55f,
        liquifyDetailLevel = 4f,
        liquifyComplexity = 2,
        liquifyShowBrushSize = true,
        liquifyAffectAnchors = true,
        liquifyAffectInHandles = true,
        liquifyAffectOutHandles = true,
      )
    }
  }

  fun applyWidthToolStroke(widthDp: Float) {
    val clamped = widthDp.coerceIn(0f, 48f)
    when (val sel = _uiState.value.primarySelected) {
      is ShapeElement -> updateSelectedShape { it.copy(strokeWidthDp = clamped) }
      is VectorPathElement -> updateSelectedVectorPath { it.copy(strokeWidthDp = clamped) }
      is DrawStrokeElement -> updateSelectedDraw { it.copy(strokeWidthPx = clamped.coerceAtLeast(1f) * 2f) }
      is VectorIconElement -> updateSelectedVectorIcon { it.copy(strokeWidthScale = (clamped / 4f).coerceIn(0.4f, 4f)) }
      else -> setBrushWidth(clamped.coerceIn(3f, 42f))
    }
  }

  fun applyWidthProfilePreset(presetName: String) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val pathEl =
      when (sel) {
        is VectorPathElement -> sel
        is ShapeElement -> if (!sel.isFrame) buildEditablePathFromShape(sel) else return
        else -> return
      }
    val nextProfile = VariableWidthHelper.presetProfile(presetName, pathEl.isClosed)
    val baseStroke = if (pathEl.strokeWidthDp < 2f) 10f else pathEl.strokeWidthDp
    val updated = pathEl.copy(widthProfile = nextProfile, strokeWidthDp = baseStroke)
    commitMutation { d ->
      d.updateActivePage { p ->
        p.copy(elements = p.elements.map { el -> if (el.id == sel.id) updated else el })
      }
    }
    _uiState.update {
      it.copy(
        selectedIds = setOf(updated.id),
        messageBanner = if (presetName == "Reset") "Uniform stroke width restored" else "Width profile: $presetName",
      )
    }
  }

  /** Ensures a shape or path is ready for local Width Tool variable-width dragging. Returns the live VectorPathElement immediately so the first tap works without waiting for recomposition. */
  fun prepareElementForWidthTool(elementId: String): VectorPathElement? {
    val doc = _uiState.value.design ?: return null
    val el = doc.activePage.elements.firstOrNull { it.id == elementId } ?: return null
    if (el.isLocked) return null
    val pathEl =
      when (el) {
        is VectorPathElement -> if (el.compoundSvgPath.isNullOrBlank()) el else return null
        is ShapeElement -> if (!el.isFrame) buildEditablePathFromShape(el) else return null
        else -> return null
      }
    val hadThinStroke = pathEl.strokeWidthDp < 1.5f
    val hasTransparentStroke =
      pathEl.strokeColorHex.isBlank() || pathEl.strokeColorHex.equals("#00000000", ignoreCase = true)
    val ensured =
      pathEl.copy(
        strokeWidthDp = if (hadThinStroke) 8f else pathEl.strokeWidthDp,
        strokeColorHex = if (hasTransparentStroke) "#0F172A" else pathEl.strokeColorHex,
      )
    updateSingleElementLive(elementId) { ensured }
    if (hadThinStroke) {
      _uiState.update {
        it.copy(messageBanner = "Added 8 pt stroke so Width Tool can reshape the line")
      }
    }
    return ensured
  }

  /**
   * Adjusts local stroke width at [anchorT] ∈ [0, 1] based on perpendicular distance from the path centerline.
   * Returns the effective width in `pt` for the live canvas HUD badge.
   */
  fun applyWidthToolAtPoint(
    elementId: String,
    anchorT: Float,
    targetWidthPx: Float,
  ): Float? {
    var resultPt: Float? = null
    updateSingleElementLive(elementId) { el ->
      val pathEl = el as? VectorPathElement ?: return@updateSingleElementLive el
      if (pathEl.nodes.size < 2 || !pathEl.compoundSvgPath.isNullOrBlank()) return@updateSingleElementLive el
      val baseStrokePx = (pathEl.strokeWidthDp.coerceAtLeast(2f)) * 2f
      val nextScale = (targetWidthPx / baseStrokePx).coerceIn(0.05f, 12f)
      val nextProfile =
        VariableWidthHelper.upsertProfilePoint(
          existing = pathEl.widthProfile,
          t = anchorT,
          newScale = nextScale,
          isClosed = pathEl.isClosed,
        )
      resultPt = (baseStrokePx * nextScale) * 0.5f
      pathEl.copy(widthProfile = nextProfile)
    }
    return resultPt
  }

  fun openFillOrStrokeColorSheet(forStroke: Boolean) {
    val isBrush = _uiState.value.primarySelected is DrawStrokeElement
    _uiState.update {
      it.copy(
        isToolsDockOpen = false,
        activeContextSheet = if (forStroke || isBrush) ContextSheet.STROKE_COLOR else ContextSheet.COLOR,
      )
    }
  }

  private fun elementPrimaryHex(el: CanvasElement): String? =
    when (el) {
      is ShapeElement -> el.fillColorHex.takeIf { it.isNotBlank() && !it.equals("#00000000", true) }
      is VectorPathElement -> (el.fillColorHex ?: el.strokeColorHex).takeIf { it.isNotBlank() }
      is TextElement -> el.colorHex.takeIf { it.isNotBlank() }
      is VectorIconElement -> el.fillColorHex.takeIf { it.isNotBlank() }
      is DrawStrokeElement -> el.colorHex.takeIf { it.isNotBlank() }
      else -> null
    }

  private data class SampledAppearance(
    val fillColorHex: String?,
    val gradientHexEnd: String? = null,
    val gradientStopsHex: List<String> = emptyList(),
    val gradientStops: List<com.example.model.GradientStop> = emptyList(),
    val gradientVector: List<Float> = emptyList(),
    val gradientType: String = "linear",
    val gradientPoints: List<com.example.model.GradientPoint> = emptyList(),
    val gradientAngleDeg: Float = 45f,
    val isRadialGradient: Boolean = false,
    val hasStrokeInfo: Boolean = false,
    val strokeColorHex: String = "#0F172A",
    val strokeWidthDp: Float = 0f,
    val strokeStyle: StrokeStyle = StrokeStyle.SOLID,
  )

  private fun sampleAppearance(el: CanvasElement): SampledAppearance =
    when (el) {
      is ShapeElement ->
        SampledAppearance(
          fillColorHex = el.fillColorHex,
          gradientHexEnd = el.gradientHexEnd,
          gradientStopsHex = el.gradientStopsHex,
          gradientStops = el.gradientStops,
          gradientVector = el.gradientVector,
          gradientType = el.gradientType,
          gradientPoints = el.gradientPoints,
          gradientAngleDeg = el.gradientAngleDeg,
          isRadialGradient = el.isRadialGradient,
          hasStrokeInfo = true,
          strokeColorHex = el.strokeColorHex,
          strokeWidthDp = el.strokeWidthDp,
          strokeStyle = el.strokeStyle,
        )
      is VectorPathElement ->
        SampledAppearance(
          fillColorHex = el.fillColorHex,
          gradientHexEnd = el.gradientHexEnd,
          gradientStopsHex = el.gradientStopsHex,
          gradientStops = el.gradientStops,
          gradientVector = el.gradientVector,
          gradientType = el.gradientType,
          gradientPoints = el.gradientPoints,
          gradientAngleDeg = el.gradientAngleDeg,
          isRadialGradient = el.isRadialGradient,
          hasStrokeInfo = true,
          strokeColorHex = el.strokeColorHex,
          strokeWidthDp = el.strokeWidthDp,
          strokeStyle = el.strokeStyle,
        )
      is TextElement ->
        SampledAppearance(
          fillColorHex = el.colorHex,
          gradientHexEnd = el.gradientHexEnd,
          gradientStopsHex = el.gradientStopsHex,
          gradientStops = el.gradientStops,
          gradientVector = el.gradientVector,
          gradientType = el.gradientType,
          gradientPoints = el.gradientPoints,
          gradientAngleDeg = el.gradientAngleDeg,
          isRadialGradient = el.isRadialGradient,
          hasStrokeInfo = !el.strokeColorHex.isNullOrBlank() || el.strokeWidthDp > 0.1f,
          strokeColorHex = el.strokeColorHex ?: "#0F172A",
          strokeWidthDp = el.strokeWidthDp,
        )
      is VectorIconElement ->
        SampledAppearance(
          fillColorHex = el.fillColorHex,
          gradientHexEnd = el.gradientHexEnd,
          gradientStopsHex = el.gradientStopsHex,
          gradientStops = el.gradientStops,
          gradientVector = el.gradientVector,
          gradientType = el.gradientType,
          gradientPoints = el.gradientPoints,
          gradientAngleDeg = el.gradientAngleDeg,
          isRadialGradient = el.isRadialGradient,
        )
      is DrawStrokeElement ->
        SampledAppearance(
          fillColorHex = el.colorHex,
          gradientHexEnd = el.gradientHexEnd,
          gradientStopsHex = el.gradientStopsHex,
          gradientStops = el.gradientStops,
          gradientVector = el.gradientVector,
          gradientType = el.gradientType,
          gradientPoints = el.gradientPoints,
          gradientAngleDeg = el.gradientAngleDeg,
          isRadialGradient = el.isRadialGradient,
          hasStrokeInfo = true,
          strokeColorHex = el.colorHex,
          strokeWidthDp = el.strokeWidthPx,
        )
      else -> SampledAppearance(fillColorHex = elementPrimaryHex(el))
    }

  private fun applyAppearanceToElement(
    target: CanvasElement,
    appearance: SampledAppearance,
    fallbackHex: String,
    forStrokeOnly: Boolean,
  ): CanvasElement {
    val strokeHex =
      if (appearance.hasStrokeInfo && appearance.strokeWidthDp > 0.1f) appearance.strokeColorHex
      else fallbackHex
    if (forStrokeOnly) {
      return when (target) {
        is ShapeElement ->
          target.copy(
            strokeColorHex = strokeHex,
            strokeWidthDp =
              if (target.strokeWidthDp <= 0.1f) {
                if (appearance.hasStrokeInfo && appearance.strokeWidthDp > 0.1f) appearance.strokeWidthDp else 4f
              } else target.strokeWidthDp,
            strokeStyle = if (appearance.hasStrokeInfo) appearance.strokeStyle else target.strokeStyle,
          )
        is VectorPathElement ->
          target.copy(
            strokeColorHex = strokeHex,
            strokeWidthDp =
              if (target.strokeWidthDp <= 0.1f) {
                if (appearance.hasStrokeInfo && appearance.strokeWidthDp > 0.1f) appearance.strokeWidthDp else 4f
              } else target.strokeWidthDp,
            strokeStyle = if (appearance.hasStrokeInfo) appearance.strokeStyle else target.strokeStyle,
          )
        is TextElement ->
          target.copy(
            strokeColorHex = strokeHex,
            strokeWidthDp = if (target.strokeWidthDp <= 0.1f) 2f else target.strokeWidthDp,
          )
        is DrawStrokeElement -> {
          val stops =
            when {
              appearance.gradientStopsHex.size >= 2 -> appearance.gradientStopsHex
              !appearance.gradientHexEnd.isNullOrBlank() -> listOf(strokeHex, appearance.gradientHexEnd)
              else -> emptyList()
            }
          val endHex = if (stops.size >= 2) (appearance.gradientHexEnd ?: stops.last()) else null
          val startHex = if (stops.size >= 2) stops.first() else strokeHex
          target.copy(
            colorHex = startHex,
            customBrushTintWithColor = if (!target.customBrushStampPath.isNullOrBlank()) true else target.customBrushTintWithColor,
            gradientHexEnd = endHex,
            gradientStopsHex = stops,
            gradientStops = if (stops.size >= 2) appearance.gradientStops else emptyList(),
            gradientVector = if (stops.size >= 2) appearance.gradientVector else emptyList(),
            gradientType = if (stops.size >= 2) appearance.gradientType else "linear",
            gradientPoints = if (stops.size >= 2 || com.example.model.GradientHelper.isFreeType(appearance.gradientType)) appearance.gradientPoints else emptyList(),
            gradientAngleDeg = appearance.gradientAngleDeg,
            isRadialGradient = stops.size >= 2 && appearance.isRadialGradient,
          )
        }
        else -> applyColorToElement(target, strokeHex)
      }
    }

    val fillHex = appearance.fillColorHex ?: fallbackHex
    val stops =
      when {
        appearance.gradientStopsHex.size >= 2 -> appearance.gradientStopsHex
        !appearance.gradientHexEnd.isNullOrBlank() -> listOf(fillHex, appearance.gradientHexEnd)
        else -> emptyList()
      }
    val endHex = if (stops.size >= 2) (appearance.gradientHexEnd ?: stops.last()) else null
    val startHex = if (stops.size >= 2) stops.first() else fillHex

    return when (target) {
      is ShapeElement ->
        target.copy(
          fillColorHex = startHex,
          gradientHexEnd = endHex,
          gradientStopsHex = stops,
          gradientStops = appearance.gradientStops,
          gradientVector = appearance.gradientVector,
          gradientType = appearance.gradientType,
          gradientPoints = appearance.gradientPoints,
          gradientAngleDeg = appearance.gradientAngleDeg,
          isRadialGradient = appearance.isRadialGradient,
          strokeColorHex = if (appearance.hasStrokeInfo) appearance.strokeColorHex else target.strokeColorHex,
          strokeWidthDp = if (appearance.hasStrokeInfo) appearance.strokeWidthDp else target.strokeWidthDp,
          strokeStyle = if (appearance.hasStrokeInfo) appearance.strokeStyle else target.strokeStyle,
        )
      is VectorPathElement ->
        target.copy(
          fillColorHex = if (stops.size >= 2) startHex else appearance.fillColorHex,
          gradientHexEnd = endHex,
          gradientStopsHex = stops,
          gradientStops = appearance.gradientStops,
          gradientVector = appearance.gradientVector,
          gradientType = appearance.gradientType,
          gradientPoints = appearance.gradientPoints,
          gradientAngleDeg = appearance.gradientAngleDeg,
          isRadialGradient = appearance.isRadialGradient,
          strokeColorHex = if (appearance.hasStrokeInfo) appearance.strokeColorHex else target.strokeColorHex,
          strokeWidthDp = if (appearance.hasStrokeInfo) appearance.strokeWidthDp else target.strokeWidthDp,
          strokeStyle = if (appearance.hasStrokeInfo) appearance.strokeStyle else target.strokeStyle,
        )
      is TextElement ->
        target.copy(
          colorHex = startHex,
          gradientHexEnd = endHex,
          gradientStopsHex = stops,
          gradientStops = appearance.gradientStops,
          gradientVector = appearance.gradientVector,
          gradientType = appearance.gradientType,
          gradientPoints = appearance.gradientPoints,
          gradientAngleDeg = appearance.gradientAngleDeg,
          isRadialGradient = appearance.isRadialGradient,
          strokeColorHex = if (appearance.hasStrokeInfo && appearance.strokeWidthDp > 0.1f) appearance.strokeColorHex else null,
          strokeWidthDp = if (appearance.hasStrokeInfo) appearance.strokeWidthDp else 0f,
        )
      is VectorIconElement ->
        target.copy(
          fillColorHex = startHex,
          gradientHexEnd = endHex,
          gradientStopsHex = stops,
          gradientStops = appearance.gradientStops,
          gradientVector = appearance.gradientVector,
          gradientType = appearance.gradientType,
          gradientPoints = appearance.gradientPoints,
          gradientAngleDeg = appearance.gradientAngleDeg,
          isRadialGradient = appearance.isRadialGradient,
        )
      is DrawStrokeElement ->
        target.copy(
          colorHex = startHex,
          customBrushTintWithColor = if (!target.customBrushStampPath.isNullOrBlank()) true else target.customBrushTintWithColor,
          gradientHexEnd = endHex,
          gradientStopsHex = stops,
          gradientStops = appearance.gradientStops,
          gradientVector = appearance.gradientVector,
          gradientType = appearance.gradientType,
          gradientPoints = appearance.gradientPoints,
          gradientAngleDeg = appearance.gradientAngleDeg,
          isRadialGradient = appearance.isRadialGradient,
        )
      else -> target
    }
  }

  fun applyEyedropperSampledHex(rawHex: String, fallbackForStroke: Boolean = false) {
    val cleanHex = rawHex.trim().uppercase(java.util.Locale.US)
    val hex = if (cleanHex.startsWith("#")) cleanHex else "#$cleanHex"
    val state = _uiState.value
    val gradStopIdx = state.eyedropperGradientTargetStopIndex
    if (gradStopIdx != null) {
      val sel = state.primarySelected
      if (sel != null && !sel.isLocked) {
        val gType = effectiveGradientTypeFor(sel)
        if (com.example.model.GradientHelper.isFreeType(gType)) {
          updateFreeformPointColor(gradStopIdx, hex, commit = true)
        } else {
          updateGradientStopColor(gradStopIdx, hex, commit = true)
        }
      }
      _uiState.update {
        it.copy(
          brushColorHex = hex,
          activeToolMode = StudioToolMode.GRADIENT_TOOL,
          eyedropperTargetIds = emptySet(),
          eyedropperAppliesToStroke = false,
          eyedropperGradientTargetStopIndex = null,
          messageBanner = "Picked $hex for gradient",
        )
      }
      return
    }
    if (state.activeContextSheet == ContextSheet.BRUSH_COLOR) {
      if (state.isPencilMode) {
        setBrushColor(hex)
        _uiState.update {
          it.copy(
            eyedropperTargetIds = emptySet(),
            eyedropperAppliesToStroke = false,
            eyedropperGradientTargetStopIndex = null,
            messageBanner = "Pencil stroke $hex",
          )
        }
        return
      }
      val restoredBrush = state.activeBrush ?: if (state.hasCustomizedBrush) state.lastCustomBrush else BrushKind.MARKER
      _uiState.update {
        it.copy(
          brushColorHex = hex,
          activeToolMode = StudioToolMode.PAINT_BRUSH,
          activeBrush = restoredBrush,
          eyedropperTargetIds = emptySet(),
          eyedropperAppliesToStroke = false,
          eyedropperGradientTargetStopIndex = null,
          messageBanner = "Brush color $hex",
        )
      }
      return
    }
    val targetIds = state.eyedropperTargetIds.ifEmpty { state.selectedIds }
    val forStroke =
      when (state.activeContextSheet) {
        ContextSheet.COLOR -> false
        ContextSheet.STROKE_COLOR -> true
        else -> state.eyedropperAppliesToStroke || fallbackForStroke
      }
    if (targetIds.isNotEmpty()) {
      commitMutation { d ->
        d.updateActivePage { page ->
          page.copy(
            elements = page.elements.map { el ->
              if (el.id in targetIds && !el.isLocked) {
                if (forStroke) {
                  when (el) {
                    is ShapeElement ->
                      el.copy(
                        strokeColorHex = hex,
                        strokeWidthDp = if (el.strokeWidthDp <= 0.1f) 4f else el.strokeWidthDp,
                      )
                    is VectorPathElement ->
                      el.copy(
                        strokeColorHex = hex,
                        strokeWidthDp = if (el.strokeWidthDp <= 0.1f) 4f else el.strokeWidthDp,
                      )
                    is TextElement ->
                      el.copy(
                        strokeColorHex = hex,
                        strokeWidthDp = if (el.strokeWidthDp <= 0.1f) 2f else el.strokeWidthDp,
                      )
                    else -> applyColorToElement(el, hex)
                  }
                } else {
                  applyColorToElement(el, hex)
                }
              } else el
            },
          )
        }
      }
    } else if (state.activeContextSheet == ContextSheet.COLOR) {
      commitMutation { d -> d.updateActivePage { it.copy(backgroundColorHex = hex) } }
    }
    _uiState.update {
      it.copy(
        brushColorHex = hex,
        activeToolMode = StudioToolMode.SELECT,
        eyedropperTargetIds = emptySet(),
        eyedropperAppliesToStroke = false,
        eyedropperGradientTargetStopIndex = null,
        selectedIds = targetIds,
        messageBanner =
          when {
            forStroke && targetIds.isNotEmpty() -> "Applied stroke color $hex"
            targetIds.isNotEmpty() -> "Applied fill color $hex"
            state.activeContextSheet == ContextSheet.COLOR -> "Artboard color $hex"
            else -> "Sampled $hex"
          },
      )
    }
  }

  private fun applyColorToElement(el: CanvasElement, hex: String): CanvasElement =
    when (el) {
      is ShapeElement ->
        el.copy(
          fillColorHex = hex,
          gradientHexEnd = null,
          gradientStopsHex = emptyList(),
          gradientStops = emptyList(),
          gradientVector = emptyList(),
          gradientType = "linear",
          gradientPoints = emptyList(),
          isRadialGradient = false,
        )
      is VectorPathElement ->
        el.copy(
          fillColorHex = hex,
          gradientHexEnd = null,
          gradientStopsHex = emptyList(),
          gradientStops = emptyList(),
          gradientVector = emptyList(),
          gradientType = "linear",
          gradientPoints = emptyList(),
          isRadialGradient = false,
        )
      is TextElement ->
        el.copy(
          colorHex = hex,
          gradientHexEnd = null,
          gradientStopsHex = emptyList(),
          gradientStops = emptyList(),
          gradientVector = emptyList(),
          gradientType = "linear",
          gradientPoints = emptyList(),
          isRadialGradient = false,
        )
      is VectorIconElement ->
        el.copy(
          fillColorHex = hex,
          gradientHexEnd = null,
          gradientStopsHex = emptyList(),
          gradientStops = emptyList(),
          gradientVector = emptyList(),
          gradientType = "linear",
          gradientPoints = emptyList(),
          isRadialGradient = false,
        )
      is DrawStrokeElement ->
        el.copy(
          colorHex = hex,
          customBrushTintWithColor = if (!el.customBrushStampPath.isNullOrBlank()) true else el.customBrushTintWithColor,
          gradientHexEnd = null,
          gradientStopsHex = emptyList(),
          gradientStops = emptyList(),
          gradientVector = emptyList(),
          gradientType = "linear",
          gradientPoints = emptyList(),
          isRadialGradient = false,
        )
      else -> el
    }

  private fun colorDistance(hexA: String, hexB: String): Double {
    val ca = runCatching { android.graphics.Color.parseColor(hexA) }.getOrNull() ?: return Double.MAX_VALUE
    val cb = runCatching { android.graphics.Color.parseColor(hexB) }.getOrNull() ?: return Double.MAX_VALUE
    val dr = (android.graphics.Color.red(ca) - android.graphics.Color.red(cb)).toDouble()
    val dg = (android.graphics.Color.green(ca) - android.graphics.Color.green(cb)).toDouble()
    val db = (android.graphics.Color.blue(ca) - android.graphics.Color.blue(cb)).toDouble()
    return kotlin.math.sqrt(dr * dr + dg * dg + db * db)
  }

  fun clearSelection() {
    commitInlineTextEdit()
    _uiState.update {
      it.copy(
        selectedIds = emptySet(),
        multiSelectMode = false,
        isDirectNodeEditing = false,
        selectedVectorNodeIndex = null,
        selectedVectorNodeIndices = emptySet(),
        activeTextSelection = null,
        activeContextSheet = null,
        eyedropperTargetIds = emptySet(),
        eyedropperAppliesToStroke = false,
        eyedropperGradientTargetStopIndex = null,
        activeToolMode =
          if (it.activeToolMode.isWarpFamilyTool ||
            it.activeToolMode == StudioToolMode.GRADIENT_TOOL ||
            it.activeToolMode == StudioToolMode.EYEDROPPER ||
            it.activeToolMode == StudioToolMode.SHAPE_BUILDER
          ) StudioToolMode.SELECT
          else it.activeToolMode,
        activeGuides = emptyList(),
        isToolPanelOpen = false,
        isToolsDockOpen = false,
      )
    }
  }

  fun renameDocument(newTitle: String) {
    val clean = newTitle.trim().take(120)
    if (clean.isEmpty()) return
    commitMutation { doc -> doc.copy(title = clean) }
  }

  fun resizeArtboard(presetName: String, widthPx: Int, heightPx: Int) {
    val clampedW = widthPx.coerceIn(50, 8000)
    val clampedH = heightPx.coerceIn(50, 8000)
    commitMutation { doc ->
      doc.copy(
        presetName = presetName,
        widthPx = clampedW,
        heightPx = clampedH,
      )
    }
    saveNow()
    _uiState.update {
      it.copy(messageBanner = "Artboard resized to $clampedW × $clampedH px")
    }
  }

  fun setPageBackgroundColor(hex: String) {
    commitMutation { doc -> doc.updateActivePage { it.copy(backgroundColorHex = hex) } }
  }

  fun setArtboardCount(targetCount: Int) {
    val cur = _uiState.value.design ?: return
    val clamped = targetCount.coerceIn(1, 20)
    if (clamped == cur.pages.size) return
    if (clamped > cur.pages.size) {
      val bg = cur.activePage.backgroundColorHex
      val extras =
        (cur.pages.size + 1..clamped).map { idx ->
          DesignPage(
            id = newId(),
            name = "Page $idx",
            backgroundColorHex = bg,
            elements = emptyList(),
          )
        }
      commitMutation { doc ->
        val nextPages = doc.pages + extras
        doc.copy(
          pages = nextPages,
          elementCount = nextPages.sumOf { it.elements.size },
        )
      }
    } else {
      val prevActiveId = cur.activePageId
      var activeWasRemoved = false
      commitMutation { doc ->
        val nextPages = doc.pages.take(clamped)
        val validActive =
          doc.activePageId.takeIf { id -> nextPages.any { it.id == id } }
            ?: nextPages.first().id
        activeWasRemoved = validActive != prevActiveId
        doc.copy(
          pages = nextPages,
          activePageId = validActive,
          elementCount = nextPages.sumOf { it.elements.size },
        )
      }
      if (activeWasRemoved) {
        _uiState.update {
          it.copy(
            selectedIds = emptySet(),
            isDirectNodeEditing = false,
            selectedVectorNodeIndex = null,
            selectedVectorNodeIndices = emptySet(),
          )
        }
      }
    }
  }

  fun addArtboardPage(name: String? = null, backgroundColorHex: String? = null) {
    val cur = _uiState.value.design ?: return
    val nextNum = cur.pages.size + 1
    val newPage =
      DesignPage(
        id = newId(),
        name = name?.trim()?.takeIf { it.isNotEmpty() } ?: "Page $nextNum",
        backgroundColorHex = backgroundColorHex ?: cur.activePage.backgroundColorHex,
        elements = emptyList(),
      )
    commitMutation { doc ->
      doc.copy(
        pages = doc.pages + newPage,
        activePageId = newPage.id,
        elementCount = doc.pages.sumOf { it.elements.size },
      )
    }
    _uiState.update {
      it.copy(
        selectedIds = emptySet(),
        activeContextSheet = null,
        messageBanner = "Added ${newPage.name}",
      )
    }
  }

  fun duplicateActivePage() {
    val cur = _uiState.value.design ?: return
    val active = cur.activePage
    val clonedElements = active.elements.map { it.duplicateWithOffset(0f) }
    val copyPage =
      active.copy(
        id = newId(),
        name = "${active.name} Copy",
        elements = clonedElements,
      )
    val insertIdx = (cur.pages.indexOfFirst { it.id == active.id }.takeIf { it >= 0 } ?: cur.pages.lastIndex) + 1
    commitMutation { doc ->
      val nextPages = doc.pages.toMutableList().apply { add(insertIdx, copyPage) }
      doc.copy(
        pages = nextPages,
        activePageId = copyPage.id,
        elementCount = nextPages.sumOf { it.elements.size },
      )
    }
    _uiState.update {
      it.copy(
        selectedIds = emptySet(),
        activeContextSheet = null,
        messageBanner = "Duplicated ${active.name}",
      )
    }
  }

  fun switchPage(pageId: String) {
    val cur = _uiState.value.design ?: return
    if (cur.activePageId == pageId || cur.pages.none { it.id == pageId }) return
    val updated = cur.copy(activePageId = pageId)
    _uiState.update {
      it.copy(
        design = updated,
        selectedIds = emptySet(),
        isDirectNodeEditing = false,
        selectedVectorNodeIndex = null,
        selectedVectorNodeIndices = emptySet(),
        activeContextSheet = null,
      )
    }
    scheduleAutosave(updated)
  }

  fun deletePage(pageId: String) {
    val cur = _uiState.value.design ?: return
    if (cur.pages.size <= 1) return
    val idx = cur.pages.indexOfFirst { it.id == pageId }
    if (idx < 0) return
    val remaining = cur.pages.filterNot { it.id == pageId }
    val nextActiveId =
      if (cur.activePageId == pageId) remaining[idx.coerceAtMost(remaining.lastIndex)].id
      else cur.activePageId
    commitMutation { doc ->
      val nextPages = doc.pages.filterNot { it.id == pageId }
      if (nextPages.isEmpty()) doc
      else {
        doc.copy(
          pages = nextPages,
          activePageId = nextActiveId,
          elementCount = nextPages.sumOf { it.elements.size },
        )
      }
    }
    _uiState.update {
      it.copy(
        selectedIds = emptySet(),
        activeContextSheet = null,
        messageBanner = "Removed artboard page",
      )
    }
  }

  fun importPickedImage(context: Context, uri: Uri, targetFrameShapeId: String? = null) {
    viewModelScope.launch {
      val importedPath =
        withContext(Dispatchers.IO) {
          try {
            val dir = File(context.filesDir, "uploads").apply { mkdirs() }
            val outFile = File(dir, "img_${System.currentTimeMillis()}.png")
            context.contentResolver.openInputStream(uri)?.use { input ->
              FileOutputStream(outFile).use { output -> input.copyTo(output) }
            }
            outFile.absolutePath
          } catch (_: Exception) {
            null
          }
        }
      if (importedPath == null) {
        _uiState.update { it.copy(messageBanner = "Could not load selected image") }
        return@launch
      }

      loadUploadsDirectory(context)

      if (targetFrameShapeId != null) {
        commitMutation { doc ->
          doc.updateActivePage { p ->
            p.copy(
              elements =
                p.elements.map { el ->
                  if (el.id == targetFrameShapeId && el is ShapeElement) {
                    el.copy(
                      isFrame = true,
                      frameImagePath = importedPath,
                      frameOriginalImagePath = null,
                    )
                  } else el
                }
            )
          }
        }
      } else {
        addImageFromPath(importedPath)
      }
    }
  }

  fun addImageFromPath(
    localFilePath: String,
    elementName: String = "Photo",
    preferredSizeFrac: Float = 0.45f,
  ) {
    val doc = _uiState.value.design ?: return
    viewModelScope.launch {
      val aspect =
        withContext(Dispatchers.IO) {
          val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
          BitmapFactory.decodeFile(localFilePath, opts)
          if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth.toFloat() / opts.outHeight.toFloat()
          else 1f
        }
      val latestDoc = _uiState.value.design ?: doc
      val baseW = (latestDoc.widthPx * preferredSizeFrac).coerceIn(140f, latestDoc.widthPx * 0.85f)
      val baseH = (baseW / aspect).coerceIn(120f, latestDoc.heightPx * 0.85f)

      val imgEl =
        ImageElement(
          id = newId(),
          name = elementName,
          x = (latestDoc.widthPx - baseW) / 2f,
          y = (latestDoc.heightPx - baseH) / 2f,
          width = baseW,
          height = baseH,
          localFilePath = localFilePath,
        )
      commitMutation { d -> d.updateActivePage { p -> p.copy(elements = p.elements + imgEl) } }
      _uiState.update {
        it.copy(
          selectedIds = setOf(imgEl.id),
          isToolPanelOpen = false,
          isToolsDockOpen = false,
          activeBrush = null,
          isEraserActive = false,
        )
      }
    }
  }

  fun addStickyNote() {
    val doc = _uiState.value.design ?: return
    val size = (min(doc.widthPx, doc.heightPx) * 0.36f).coerceIn(180f, 380f)
    val note =
      ShapeElement(
        id = newId(),
        name = "Sticky Note",
        x = (doc.widthPx - size) / 2f,
        y = (doc.heightPx - size) / 2f,
        width = size,
        height = size,
        shapeKind = ShapeKind.RECTANGLE,
        fillColorHex = "#FEF08A",
        cornerRadiusDp = 12f,
        effect = ElementEffect.DROP_SHADOW,
        labelText = "Idea note",
        labelColorHex = "#0F172A",
        labelFontSizeSp = 34f,
      )
    commitMutation { d -> d.updateActivePage { p -> p.copy(elements = p.elements + note) } }
    _uiState.update {
      it.copy(
        selectedIds = setOf(note.id),
        isToolPanelOpen = false,
        isToolsDockOpen = false,
      )
    }
  }

  fun addTextPreset(
    label: String,
    text: String,
    fontSizeSp: Float,
    isBold: Boolean,
    fontKey: String = "space_grotesk",
    isTextBox: Boolean = false,
    isVertical: Boolean = false,
    curveDegrees: Float = 0f,
  ) {
    val doc = _uiState.value.design ?: return
    val baseW =
      if (isVertical && !isTextBox) (fontSizeSp * 2.4f).coerceIn(120f, doc.widthPx * 0.45f)
      else (doc.widthPx * 0.68f).coerceIn(220f, doc.widthPx * 0.9f)
    val baseH =
      if (isVertical) (doc.heightPx * 0.56f).coerceIn(220f, doc.heightPx * 0.85f)
      else (fontSizeSp * 2.1f).coerceAtLeast(84f)
    val rawEl =
      TextElement(
        id = newId(),
        name = label,
        x = (doc.widthPx - baseW) / 2f,
        y = (doc.heightPx - baseH) / 2f,
        width = baseW,
        height = baseH,
        text = text,
        fontFamilyKey = fontKey,
        fontSizeSp = fontSizeSp,
        colorHex = "#0F172A",
        isBold = isBold,
        textAlign = CanvasTextAlign.CENTER,
        isTextBox = isTextBox,
        isVertical = isVertical,
        curveDegrees = curveDegrees,
      )
    val ctx = appContext
    val el =
      if (ctx != null && !isVertical && kotlin.math.abs(curveDegrees) < 1f) {
        val fitted =
          if (isTextBox) TextMetricsHelper.fitTextBoxInitialBounds(ctx, rawEl)
          else TextMetricsHelper.fitPointText(ctx, rawEl)
        fitted.copy(
          x = (doc.widthPx - fitted.width) / 2f,
          y = (doc.heightPx - fitted.height) / 2f,
        )
      } else if (!isTextBox && ctx != null) {
        val fitted = TextMetricsHelper.fitPointText(ctx, rawEl)
        fitted.copy(
          x = (doc.widthPx - fitted.width) / 2f,
          y = (doc.heightPx - fitted.height) / 2f,
        )
      } else {
        rawEl
      }
    commitMutation { d -> d.updateActivePage { page -> page.copy(elements = page.elements + el) } }
    _uiState.update {
      it.copy(
        selectedIds = setOf(el.id),
        isToolPanelOpen = false,
        isToolsDockOpen = false,
        activeBrush = null,
        isEraserActive = false,
      )
    }
  }

  fun addFontCombination(combo: FontCombination) {
    val doc = _uiState.value.design ?: return
    val ctx = appContext
    val created =
      combo.createElements(doc.widthPx, doc.heightPx).map { el ->
        if (el is TextElement && ctx != null && !el.isTextBox && kotlin.math.abs(el.curveDegrees) < 1f) {
          TextMetricsHelper.fitPointText(ctx, el)
        } else {
          el
        }
      }
    commitMutation { d -> d.updateActivePage { page -> page.copy(elements = page.elements + created) } }
    _uiState.update {
      it.copy(
        selectedIds = created.map { el -> el.id }.toSet(),
        isToolPanelOpen = false,
        isToolsDockOpen = false,
        activeBrush = null,
        isEraserActive = false,
      )
    }
  }

  fun addShape(kind: ShapeKind, fillColorHex: String = "#B4B4B4") {
    val doc = _uiState.value.design ?: return
    val baseSize = (min(doc.widthPx, doc.heightPx) * 0.34f).coerceIn(140f, 460f)
    val elWidth =
      when (kind) {
        ShapeKind.LINE, ShapeKind.DASHED_LINE, ShapeKind.DOTTED_LINE -> baseSize * 1.4f
        ShapeKind.UP_ARROW, ShapeKind.DOWN_ARROW -> baseSize * 0.65f
        else -> baseSize
      }
    val elHeight =
      when (kind) {
        ShapeKind.LINE, ShapeKind.DASHED_LINE, ShapeKind.DOTTED_LINE -> 36f
        ShapeKind.ARROW, ShapeKind.LEFT_ARROW, ShapeKind.DOUBLE_ARROW -> baseSize * 0.65f
        else -> baseSize
      }
    val isStrokeLine = kind.isStrokeOnlyLineTool
    val effectiveFill =
      if (isStrokeLine && fillColorHex == "#B4B4B4") "#0F172A"
      else fillColorHex
    val el =
      ShapeElement(
        id = newId(),
        name = kind.label,
        x = (doc.widthPx - elWidth) / 2f,
        y = (doc.heightPx - elHeight) / 2f,
        width = elWidth,
        height = elHeight,
        shapeKind = kind,
        fillColorHex = effectiveFill,
        strokeColorHex = if (isStrokeLine) effectiveFill else "#0F172A",
        strokeWidthDp = if (isStrokeLine) 4f else 0f,
        cornerRadiusDp = 0f,
        sides =
          when (kind) {
            ShapeKind.STAR -> 5
            ShapeKind.STAR_4 -> 4
            ShapeKind.STAR_6 -> 6
            ShapeKind.STAR_7 -> 7
            ShapeKind.STAR_8 -> 8
            ShapeKind.STAR_10 -> 10
            ShapeKind.BURST -> 14
            else -> 6
          },
      )
    commitMutation { d -> d.updateActivePage { page -> page.copy(elements = page.elements + el) } }
    _uiState.update {
      it.copy(
        selectedIds = setOf(el.id),
        isToolPanelOpen = false,
        isToolsDockOpen = false,
        activeBrush = null,
        isEraserActive = false,
      )
    }
  }

  fun addCustomSizedShape(
    kind: ShapeKind,
    widthPx: Float,
    heightPx: Float,
    fillColorHex: String = "#B4B4B4",
  ) {
    val doc = _uiState.value.design ?: return
    val w = widthPx.coerceIn(4f, 8000f)
    val h = heightPx.coerceIn(4f, 8000f)
    val isStrokeLine = kind.isStrokeOnlyLineTool
    val effectiveFill = if (isStrokeLine && fillColorHex == "#B4B4B4") "#0F172A" else fillColorHex
    val el =
      ShapeElement(
        id = newId(),
        name = kind.label,
        x = (doc.widthPx - w) / 2f,
        y = (doc.heightPx - h) / 2f,
        width = w,
        height = h,
        shapeKind = kind,
        fillColorHex = effectiveFill,
        strokeColorHex = if (isStrokeLine) effectiveFill else "#0F172A",
        strokeWidthDp = if (isStrokeLine) 4f else 0f,
        cornerRadiusDp = if (kind == ShapeKind.ROUNDED_RECT) min(w, h) * 0.14f else 0f,
        sides =
          when (kind) {
            ShapeKind.STAR -> 5
            ShapeKind.STAR_4 -> 4
            ShapeKind.STAR_6 -> 6
            ShapeKind.STAR_7 -> 7
            ShapeKind.STAR_8 -> 8
            ShapeKind.STAR_10 -> 10
            ShapeKind.BURST -> 14
            else -> 6
          },
      )
    commitMutation { d -> d.updateActivePage { page -> page.copy(elements = page.elements + el) } }
    _uiState.update {
      it.copy(
        selectedIds = setOf(el.id),
        isToolPanelOpen = false,
        isToolsDockOpen = false,
        activeBrush = null,
        isEraserActive = false,
      )
    }
  }

  fun setShapeBuilderMode(mode: ShapeBuilderMode) {
    _uiState.update { it.copy(shapeBuilderMode = mode) }
  }

  fun applyShapeBuilderGesture(
    regions: List<ShapeBuilderRegion>,
    touchedIds: Set<Int>,
    applyToStroke: Boolean,
    faceMask: PlanarFaceMask? = null,
  ) {
    if (regions.isEmpty() || touchedIds.isEmpty()) return
    val state = _uiState.value
    val sourceIds = regions.flatMap { it.sourceElementIds }.toSet()
    val firstSource = state.design?.activePage?.elements?.firstOrNull { it.id in sourceIds }
    val rawHex =
      if (applyToStroke) {
        when (firstSource) {
          is ShapeElement -> firstSource.strokeColorHex
          is VectorPathElement -> firstSource.strokeColorHex
          else -> state.brushColorHex
        }
      } else {
        when (firstSource) {
          is ShapeElement ->
            if (!firstSource.shapeKind.isStrokeOnlyLineTool) firstSource.fillColorHex else null
          is VectorPathElement -> firstSource.fillColorHex
          is VectorIconElement -> firstSource.fillColorHex
          else -> null
        }
      }
    val activeHex =
      rawHex?.takeIf {
        it.isNotBlank() &&
          !it.equals("#00000000", ignoreCase = true) &&
          !it.equals("transparent", ignoreCase = true)
      }

    val sourceElements = state.design?.activePage?.elements?.filter { it.id in sourceIds }.orEmpty()
    val (emitted, createdIds) =
      ShapeBuilderEngine.applyGesture(
        regions = regions,
        touchedIds = touchedIds,
        mode = state.shapeBuilderMode,
        applyToStroke = applyToStroke,
        activeColorHex = activeHex,
        faceMask = faceMask,
        sourceElements = sourceElements,
      )
    if (emitted.isEmpty() && state.shapeBuilderMode == ShapeBuilderMode.ADD) return

    commitMutation { doc ->
      doc.updateActivePage { p ->
        val firstIdx = p.elements.indexOfFirst { it.id in sourceIds }.coerceAtLeast(0)
        val remaining = p.elements.filterNot { it.id in sourceIds }.toMutableList()
        val insertAt = firstIdx.coerceIn(0, remaining.size)
        remaining.addAll(insertAt, emitted)
        p.copy(elements = remaining)
      }
    }
    _uiState.update {
      val nextSelected =
        when {
          emitted.size >= 2 -> emitted.map { el -> el.id }.toSet()
          createdIds.isNotEmpty() -> createdIds.toSet()
          else -> emitted.map { el -> el.id }.toSet()
        }
      it.copy(
        selectedIds = nextSelected,
        messageBanner =
          if (state.shapeBuilderMode == ShapeBuilderMode.ADD) {
            if (emitted.size <= 1) "Merged into final shape" else "Merged region — drag again or Remove extras"
          } else {
            "Removed region"
          },
      )
    }
  }

  fun addVectorIcon(
    entry: VectorIconEntry,
    colorHex: String = "#0F172A",
  ) {
    val doc = _uiState.value.design ?: return
    val sizePx = (min(doc.widthPx, doc.heightPx) * 0.24f).coerceIn(120f, 360f)
    val el =
      VectorIconElement(
        id = newId(),
        name = entry.displayName,
        x = (doc.widthPx - sizePx) / 2f,
        y = (doc.heightPx - sizePx) / 2f,
        width = sizePx,
        height = sizePx,
        iconId = entry.id,
        categoryId = entry.category.id,
        primitives = entry.primitives,
        fillColorHex = colorHex,
      )
    commitMutation { d -> d.updateActivePage { page -> page.copy(elements = page.elements + el) } }
    _uiState.update {
      it.copy(
        selectedIds = setOf(el.id),
        isToolPanelOpen = false,
        isToolsDockOpen = false,
        activeBrush = null,
        isEraserActive = false,
      )
    }
  }

  fun addFrameShape(kind: ShapeKind) {
    val doc = _uiState.value.design ?: return
    val baseSize = (min(doc.widthPx, doc.heightPx) * 0.40f).coerceIn(160f, 520f)
    val frame =
      ShapeElement(
        id = newId(),
        name = "${kind.label} Frame",
        x = (doc.widthPx - baseSize) / 2f,
        y = (doc.heightPx - baseSize) / 2f,
        width = baseSize,
        height = baseSize,
        shapeKind = kind,
        fillColorHex = "#CBD5E1",
        isFrame = true,
      )
    commitMutation { d -> d.updateActivePage { p -> p.copy(elements = p.elements + frame) } }
    _uiState.update {
      it.copy(
        selectedIds = setOf(frame.id),
        isToolPanelOpen = false,
        isToolsDockOpen = false,
      )
    }
  }

  fun addPhotoGrid(preset: CatalogItem.GridPresetItem) {
    val doc = _uiState.value.design ?: return
    val spanW = doc.widthPx * 0.80f
    val spanH = doc.heightPx * 0.56f
    val startX = (doc.widthPx - spanW) / 2f
    val startY = (doc.heightPx - spanH) / 2f
    val gid = newId()
    val created =
      preset.cells.mapIndexed { idx, cell ->
        ShapeElement(
          id = newId(),
          name = "${preset.title} ${idx + 1}",
          x = startX + cell.leftFrac * spanW,
          y = startY + cell.topFrac * spanH,
          width = (cell.widthFrac * spanW).coerceAtLeast(48f),
          height = (cell.heightFrac * spanH).coerceAtLeast(48f),
          groupId = gid,
          shapeKind = cell.shapeKind,
          cornerRadiusDp = cell.cornerRadiusDp,
          fillColorHex = "#CBD5E1",
          isFrame = true,
        )
      }
    commitMutation { d -> d.updateActivePage { p -> p.copy(elements = p.elements + created) } }
    _uiState.update {
      it.copy(
        selectedIds = created.map { el -> el.id }.toSet(),
        isToolPanelOpen = false,
        isToolsDockOpen = false,
      )
    }
  }

  fun addCatalogGraphic(
    context: Context,
    item: CatalogItem.GraphicPresetItem,
    customTintHex: String?,
  ) {
    viewModelScope.launch {
      try {
        val filePath = ElementsCatalog.materializeGraphicBitmap(context, item, customTintHex)
        addImageFromPath(filePath, elementName = item.title, preferredSizeFrac = 0.34f)
      } catch (e: Exception) {
        _uiState.update { it.copy(messageBanner = e.localizedMessage ?: "Could not add graphic") }
      }
    }
  }

  fun addTable(rows: Int = 3, cols: Int = 3, defaultCells: List<String> = emptyList()) {
    val doc = _uiState.value.design ?: return
    val w = (doc.widthPx * 0.68f).coerceIn(260f, doc.widthPx * 0.9f)
    val h = (doc.heightPx * 0.34f).coerceIn(160f, doc.heightPx * 0.7f)
    val table =
      TableElement(
        id = newId(),
        name = "Table",
        x = (doc.widthPx - w) / 2f,
        y = (doc.heightPx - h) / 2f,
        width = w,
        height = h,
        rows = rows,
        columns = cols,
        cells = List(rows * cols) { idx -> defaultCells.getOrElse(idx) { "" } },
      )
    commitMutation { d -> d.updateActivePage { page -> page.copy(elements = page.elements + table) } }
    _uiState.update {
      it.copy(
        selectedIds = setOf(table.id),
        isToolPanelOpen = false,
        isToolsDockOpen = false,
        activeBrush = null,
        isEraserActive = false,
      )
    }
  }

  fun addDrawStroke(artboardPoints: List<Offset>) {
    val state = _uiState.value
    val brush = state.activeBrush ?: return
    if (artboardPoints.isEmpty()) return

    val activeCustom =
      state.activeCustomBrushId?.let { id -> state.customBrushes.firstOrNull { it.id == id } }
    val effectiveWidth =
      if (activeCustom != null) state.brushStrokeWidthPx
      else state.brushStrokeWidthPx * brush.widthMultiplier

    val smoothedPoints =
      com.example.ui.components.BrushStrokeRenderer.smoothDrawnStroke(
        rawPoints = artboardPoints,
        effectiveStrokeWidth = effectiveWidth,
      )
    if (smoothedPoints.isEmpty()) return

    val minX = smoothedPoints.minOf { it.x }
    val minY = smoothedPoints.minOf { it.y }
    val maxX = smoothedPoints.maxOf { it.x }
    val maxY = smoothedPoints.maxOf { it.y }
    val pad = (effectiveWidth * 0.75f).coerceAtLeast(24f)
    val boxX = minX - pad
    val boxY = minY - pad
    val boxW = (maxX - minX + pad * 2f).coerceAtLeast(48f)
    val boxH = (maxY - minY + pad * 2f).coerceAtLeast(48f)

    val normPoints =
      smoothedPoints.map { pt ->
        DrawPoint(
          xFraction = ((pt.x - boxX) / boxW).coerceIn(0f, 1f),
          yFraction = ((pt.y - boxY) / boxH).coerceIn(0f, 1f),
        )
      }

    val strokeEl =
      DrawStrokeElement(
        id = newId(),
        name = activeCustom?.name ?: brush.label,
        x = boxX,
        y = boxY,
        width = boxW,
        height = boxH,
        brushKind = brush,
        colorHex = state.brushColorHex,
        strokeWidthPx = state.brushStrokeWidthPx,
        nibAngleDeg = state.brushNibAngleDeg,
        nibRoundnessPct = state.brushNibRoundnessPct,
        points = normPoints,
        customBrushId = activeCustom?.id,
        customBrushStampPath = activeCustom?.stampFilePath,
        customBrushSpacingPct = activeCustom?.spacingPct ?: 14f,
        customBrushFollowPath = activeCustom?.followPath ?: true,
        customBrushTintWithColor = activeCustom?.tintWithColor ?: false,
        customBrushMode = activeCustom?.renderMode?.name ?: "STAMP",
        customBrushUseSoftTip = activeCustom?.useSoftTip ?: false,
        customBrushScatterPct = activeCustom?.scatterPct ?: 0f,
        customBrushScatterCount = activeCustom?.scatterCount ?: 1,
        customBrushSizeJitterPct = activeCustom?.sizeJitterPct ?: 0f,
        customBrushAngleJitterPct = activeCustom?.angleJitterPct ?: 0f,
        customBrushFlowPct = activeCustom?.flowPct ?: 100f,
        customBrushFlipX = activeCustom?.flipX ?: false,
        customBrushFlipY = activeCustom?.flipY ?: false,
        customBrushSeed = (System.nanoTime() and 0x7FFFFFFFL).toInt(),
      )
    commitMutation { doc -> doc.updateActivePage { page -> page.copy(elements = page.elements + strokeEl) } }
  }

  fun setPencilSmoothness(value: Float) {
    _uiState.update { it.copy(pencilSmoothness = value.coerceIn(0f, 1f)) }
  }

  fun togglePencilAutoClose() {
    _uiState.update { it.copy(pencilAutoClose = !it.pencilAutoClose) }
  }

  fun setPencilUseStroke(enabled: Boolean) {
    val state = _uiState.value
    val targetFill = if (!enabled && state.pencilFillHex == null) state.brushColorHex else state.pencilFillHex
    _uiState.update { it.copy(pencilUseStroke = enabled, pencilFillHex = targetFill) }
    if (state.selectedIds.isNotEmpty()) {
      commitMutation { doc ->
        doc.updateActivePage { page ->
          page.copy(
            elements = page.elements.map { el ->
              if (el.id in state.selectedIds && el is VectorPathElement && !el.isLocked) {
                val safeFill = if (!enabled && el.fillColorHex == null) targetFill else el.fillColorHex
                el.copy(
                  strokeWidthDp = if (enabled) state.brushStrokeWidthPx.coerceAtLeast(1f) else 0f,
                  fillColorHex = safeFill,
                )
              } else el
            }
          )
        }
      }
    }
  }

  fun setPencilFillHex(hex: String?) {
    val state = _uiState.value
    val keepStroke = if (hex == null) true else state.pencilUseStroke
    _uiState.update { it.copy(pencilFillHex = hex, pencilUseStroke = keepStroke) }
    if (state.selectedIds.isNotEmpty()) {
      commitMutation { doc ->
        doc.updateActivePage { page ->
          page.copy(
            elements = page.elements.map { el ->
              if (el.id in state.selectedIds && el is VectorPathElement && !el.isLocked) {
                el.copy(
                  fillColorHex = hex,
                  gradientHexEnd = if (hex == null) null else el.gradientHexEnd,
                  gradientStopsHex = if (hex == null) emptyList() else el.gradientStopsHex,
                  gradientStops = if (hex == null) emptyList() else el.gradientStops,
                  gradientPoints = if (hex == null) emptyList() else el.gradientPoints,
                  strokeWidthDp = if (hex == null && el.strokeWidthDp <= 0f) state.brushStrokeWidthPx.coerceAtLeast(2f) else el.strokeWidthDp,
                )
              } else el
            }
          )
        }
      }
    }
  }

  fun openPencilGradientTool() {
    val state = _uiState.value
    val selPath = state.primarySelected as? VectorPathElement
    if (selPath == null) {
      _uiState.update { it.copy(messageBanner = "Draw a pencil shape first to apply a gradient") }
      return
    }
    if (selPath.fillColorHex == null) {
      val baseHex = selPath.strokeColorHex
      val endHex = "#6366F1"
      commitMutation { doc ->
        doc.updateActivePage { page ->
          page.copy(
            elements = page.elements.map { el ->
              if (el.id == selPath.id && el is VectorPathElement && !el.isLocked) {
                el.copy(
                  fillColorHex = baseHex,
                  gradientHexEnd = endHex,
                  gradientType = "linear",
                  gradientAngleDeg = 45f,
                  gradientStops = listOf(
                    com.example.model.GradientStop(0f, baseHex, 1f),
                    com.example.model.GradientStop(1f, endHex, 1f),
                  ),
                )
              } else el
            }
          )
        }
      }
    }
    selectStudioTool(StudioToolMode.GRADIENT_TOOL)
  }

  fun exitPencilTool() {
    _uiState.update {
      it.copy(
        activeToolMode = StudioToolMode.SELECT,
        activeContextSheet = null,
      )
    }
  }

  fun addPencilVectorPath(artboardPoints: List<Offset>) {
    val state = _uiState.value
    val fit =
      com.example.model.PencilPathFitter.fit(
        rawPoints = artboardPoints,
        smoothness = state.pencilSmoothness,
        autoClose = state.pencilAutoClose,
      ) ?: return

    val useStroke = state.pencilUseStroke || state.pencilFillHex == null
    val pathEl =
      VectorPathElement(
        id = newId(),
        name = if (fit.isClosed) "Pencil Shape" else "Pencil Path",
        x = fit.x,
        y = fit.y,
        width = fit.width,
        height = fit.height,
        nodes = fit.nodes,
        isClosed = fit.isClosed,
        fillColorHex = state.pencilFillHex,
        strokeColorHex = state.brushColorHex,
        strokeWidthDp = if (useStroke) state.brushStrokeWidthPx.coerceAtLeast(1f) else 0f,
      )
    commitMutation { doc ->
      doc.updateActivePage { page -> page.copy(elements = page.elements + pathEl) }
    }
    _uiState.update {
      it.copy(
        selectedIds = setOf(pathEl.id),
        selectedVectorNodeIndex = null,
        selectedVectorNodeIndices = emptySet(),
      )
    }
  }

  fun eraseStrokeAt(artboardPos: Offset) {
    val doc = _uiState.value.design ?: return
    val hit =
      doc.activePage.elements
        .filterIsInstance<DrawStrokeElement>()
        .lastOrNull { el ->
          !el.isLocked &&
            artboardPos.x in (el.x - 16f)..(el.x + el.width + 16f) &&
            artboardPos.y in (el.y - 16f)..(el.y + el.height + 16f)
        } ?: return
    commitMutation { d ->
      d.updateActivePage { page -> page.copy(elements = page.elements.filterNot { it.id == hit.id }) }
    }
  }

  fun beginElementGesture() {
    if (gestureSnapshotBeforeDrag == null) {
      gestureSnapshotBeforeDrag = _uiState.value.design
    }
    dragCumDx = 0f
    dragCumDy = 0f
    dragStartPositions = _uiState.value.selectedElements.associate { it.id to (it.x to it.y) }
  }

  fun dragSelectedElements(deltaArtboardX: Float, deltaArtboardY: Float) {
    val state = _uiState.value
    val doc = state.design ?: return
    val page = doc.activePage
    val selected = page.elements.filter { it.id in state.selectedIds && !it.isLocked }
    if (selected.isEmpty()) return

    if (dragStartPositions.isEmpty()) {
      dragStartPositions = selected.associate { it.id to (it.x to it.y) }
      dragCumDx = 0f
      dragCumDy = 0f
    }

    dragCumDx += deltaArtboardX
    dragCumDy += deltaArtboardY

    val rawOrigins = selected.associate { el ->
      val origin = dragStartPositions[el.id] ?: (el.x to el.y)
      el.id to ((origin.first + dragCumDx) to (origin.second + dragCumDy))
    }

    val minX = selected.minOf { rawOrigins[it.id]!!.first }
    val minY = selected.minOf { rawOrigins[it.id]!!.second }
    val maxX = selected.maxOf { rawOrigins[it.id]!!.first + it.width }
    val maxY = selected.maxOf { rawOrigins[it.id]!!.second + it.height }
    val centerX = (minX + maxX) / 2f
    val centerY = (minY + maxY) / 2f

    var snapDx = 0f
    var snapDy = 0f
    val guides = mutableListOf<SnapGuide>()

    if (state.snapToGuides) {
      val threshold = (7f / state.zoomScale.coerceAtLeast(0.4f)).coerceIn(1.5f, 8.5f)
      var bestXDist = threshold
      var snappedXTarget: Float? = null
      var bestYDist = threshold
      var snappedYTarget: Float? = null

      fun testXTarget(t: Float) {
        val d1 = abs(t - minX)
        if (d1 < bestXDist) { bestXDist = d1; snapDx = t - minX; snappedXTarget = t }
        val d2 = abs(t - centerX)
        if (d2 < bestXDist) { bestXDist = d2; snapDx = t - centerX; snappedXTarget = t }
        val d3 = abs(t - maxX)
        if (d3 < bestXDist) { bestXDist = d3; snapDx = t - maxX; snappedXTarget = t }
      }

      fun testYTarget(t: Float) {
        val d1 = abs(t - minY)
        if (d1 < bestYDist) { bestYDist = d1; snapDy = t - minY; snappedYTarget = t }
        val d2 = abs(t - centerY)
        if (d2 < bestYDist) { bestYDist = d2; snapDy = t - centerY; snappedYTarget = t }
        val d3 = abs(t - maxY)
        if (d3 < bestYDist) { bestYDist = d3; snapDy = t - maxY; snappedYTarget = t }
      }

      testXTarget(0f)
      testXTarget(doc.widthPx / 2f)
      testXTarget(doc.widthPx.toFloat())
      testYTarget(0f)
      testYTarget(doc.heightPx / 2f)
      testYTarget(doc.heightPx.toFloat())

      for (sibling in page.elements) {
        if (!sibling.isVisible || sibling.id in state.selectedIds) continue
        testXTarget(sibling.x)
        testXTarget(sibling.x + sibling.width / 2f)
        testXTarget(sibling.x + sibling.width)
        testYTarget(sibling.y)
        testYTarget(sibling.y + sibling.height / 2f)
        testYTarget(sibling.y + sibling.height)
      }

      if (snappedXTarget != null) guides.add(SnapGuide(isVertical = true, artboardPos = snappedXTarget!!))
      if (snappedYTarget != null) guides.add(SnapGuide(isVertical = false, artboardPos = snappedYTarget!!))
    }

    val updatedDoc =
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in state.selectedIds && !el.isLocked) {
                val rawPos = rawOrigins[el.id] ?: (el.x to el.y)
                el.withBounds(x = rawPos.first + snapDx, y = rawPos.second + snapDy)
              } else {
                el
              }
            }
        )
      }
    _uiState.update { it.copy(design = updatedDoc, activeGuides = guides) }
  }

  fun setSnapGuides(guides: List<SnapGuide>) {
    _uiState.update { it.copy(activeGuides = guides) }
  }

  fun updateSingleElementLive(elementId: String, transform: (CanvasElement) -> CanvasElement) {
    val doc = _uiState.value.design ?: return
    val updatedDoc =
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id == elementId && !el.isLocked) transform(el) else el
            }
        )
      }
    _uiState.update { it.copy(design = updatedDoc) }
  }

  fun updateElementsLive(transforms: Map<String, (CanvasElement) -> CanvasElement>) {
    if (transforms.isEmpty()) return
    val doc = _uiState.value.design ?: return
    val updatedDoc =
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              val fn = transforms[el.id]
              if (fn != null && !el.isLocked) fn(el) else el
            }
        )
      }
    _uiState.update { it.copy(design = updatedDoc) }
  }

  fun commitElementGesture() {
    val before = gestureSnapshotBeforeDrag
    gestureSnapshotBeforeDrag = null
    dragStartPositions = emptyMap()
    dragCumDx = 0f
    dragCumDy = 0f
    val current = _uiState.value.design
    _uiState.update { it.copy(activeGuides = emptyList()) }
    if (before != null && current != null && before != current) {
      pushUndoSnapshot(before)
      scheduleAutosave(current)
    }
  }

  fun cancelElementGesture() {
    val before = gestureSnapshotBeforeDrag
    gestureSnapshotBeforeDrag = null
    dragStartPositions = emptyMap()
    dragCumDx = 0f
    dragCumDy = 0f
    _uiState.update { state ->
      state.copy(
        design = before ?: state.design,
        activeGuides = emptyList(),
      )
    }
  }

  // --- Adobe Illustrator Pen Tool, Curvature Tool & Direct Selection Node Editing ---

  fun addPenOrCurvatureNode(artX: Float, artY: Float, isCurvature: Boolean) {
    draftNodeRedoStack.clear()
    _uiState.update { state ->
      val raw = state.draftPathNodes + DraftVectorNode(x = artX, y = artY, isSmooth = isCurvature)
      val nextNodes = if (isCurvature) recomputeDraftCurvatureHandles(raw, isClosed = false) else raw
      state.copy(
        draftPathNodes = nextNodes,
        selectedDraftNodeIndex = nextNodes.lastIndex,
        canUndo = true,
        canRedo = redoStack.isNotEmpty(),
      )
    }
  }

  fun updateLastPenHandles(handleOutDx: Float, handleOutDy: Float) {
    _uiState.update { state ->
      if (state.draftPathNodes.isEmpty()) return@update state
      val list = state.draftPathNodes.toMutableList()
      val lastIdx = list.lastIndex
      val last = list[lastIdx]
      list[lastIdx] =
        last.copy(
          handleInDx = -handleOutDx,
          handleInDy = -handleOutDy,
          handleOutDx = handleOutDx,
          handleOutDy = handleOutDy,
          isSmooth = true,
        )
      state.copy(draftPathNodes = list, selectedDraftNodeIndex = lastIdx)
    }
  }

  fun moveDraftNode(index: Int, artX: Float, artY: Float) {
    _uiState.update { state ->
      val list = state.draftPathNodes.toMutableList()
      if (index !in list.indices) return@update state
      list[index] = list[index].copy(x = artX, y = artY)
      val updated =
        if (state.activeToolMode == StudioToolMode.CURVATURE) {
          recomputeDraftCurvatureHandles(list, isClosed = false)
        } else {
          list
        }
      state.copy(draftPathNodes = updated, selectedDraftNodeIndex = index)
    }
  }

  fun toggleDraftNodeSmooth(index: Int) {
    _uiState.update { state ->
      val list = state.draftPathNodes.toMutableList()
      if (index !in list.indices) return@update state
      val cur = list[index]
      val nextSmooth = !cur.isSmooth
      list[index] =
        if (!nextSmooth) {
          cur.copy(isSmooth = false, handleInDx = 0f, handleInDy = 0f, handleOutDx = 0f, handleOutDy = 0f)
        } else {
          cur.copy(isSmooth = true)
        }
      val recomputed = recomputeDraftCurvatureHandles(list, isClosed = false)
      // Preserve explicit manual non-curvature handles on other smooth nodes when in PEN mode
      val finalNodes =
        if (state.activeToolMode == StudioToolMode.CURVATURE) recomputed
        else {
          list.mapIndexed { idx, n -> if (idx == index) recomputed[idx] else n }
        }
      state.copy(draftPathNodes = finalNodes, selectedDraftNodeIndex = index)
    }
  }

  fun undoLastDraftNode() {
    val state = _uiState.value
    if (state.draftPathNodes.isEmpty()) return
    val popped = state.draftPathNodes.last()
    val trimmed = state.draftPathNodes.dropLast(1)
    val next =
      if (state.activeToolMode == StudioToolMode.CURVATURE) recomputeDraftCurvatureHandles(trimmed, false)
      else trimmed
    draftNodeRedoStack.addLast(popped)
    _uiState.update {
      it.copy(
        draftPathNodes = next,
        selectedDraftNodeIndex = next.lastIndex.takeIf { idx -> idx >= 0 },
        canUndo = undoStack.isNotEmpty() || next.isNotEmpty(),
        canRedo = redoStack.isNotEmpty() || draftNodeRedoStack.isNotEmpty(),
      )
    }
  }

  fun cancelDraftPath() {
    draftNodeRedoStack.clear()
    _uiState.update {
      it.copy(
        draftPathNodes = emptyList(),
        selectedDraftNodeIndex = null,
        activeToolMode = StudioToolMode.SELECT,
        canUndo = undoStack.isNotEmpty(),
        canRedo = redoStack.isNotEmpty(),
      )
    }
  }

  fun setDraftPathFillHex(hex: String?) {
    _uiState.update { it.copy(draftPathFillHex = hex) }
  }

  fun finishDraftPath(close: Boolean) {
    val state = _uiState.value
    val rawNodes = state.draftPathNodes
    draftNodeRedoStack.clear()
    if (rawNodes.size < 2) {
      _uiState.update {
        it.copy(
          draftPathNodes = emptyList(),
          selectedDraftNodeIndex = null,
          canUndo = undoStack.isNotEmpty(),
          canRedo = redoStack.isNotEmpty(),
        )
      }
      return
    }
    val nodes =
      if (state.activeToolMode == StudioToolMode.CURVATURE) {
        recomputeDraftCurvatureHandles(rawNodes, isClosed = close && rawNodes.size >= 3)
      } else {
        rawNodes
      }

    val isClosed = close && nodes.size >= 3
    val absAsAnchors =
      nodes.map { n ->
        VectorAnchorNode(
          xFraction = n.x,
          yFraction = n.y,
          handleInDx = n.handleInDx,
          handleInDy = n.handleInDy,
          handleOutDx = n.handleOutDx,
          handleOutDy = n.handleOutDy,
          isSmooth = n.isSmooth,
        )
      }
    val tight = TightShapeGeometry.computeTightAnchorBounds(absAsAnchors, isClosed)
    val spanX = tight[2] - tight[0]
    val spanY = tight[3] - tight[1]
    val boxW = spanX.coerceAtLeast(24f)
    val boxH = spanY.coerceAtLeast(24f)
    val minX = if (spanX < 24f) (tight[0] + tight[2]) / 2f - boxW / 2f else tight[0]
    val minY = if (spanY < 24f) (tight[1] + tight[3]) / 2f - boxH / 2f else tight[1]

    val normNodes =
      nodes.map { n ->
        VectorAnchorNode(
          xFraction = (n.x - minX) / boxW,
          yFraction = (n.y - minY) / boxH,
          handleInDx = n.handleInDx / boxW,
          handleInDy = n.handleInDy / boxH,
          handleOutDx = n.handleOutDx / boxW,
          handleOutDy = n.handleOutDy / boxH,
          isSmooth = n.isSmooth,
        )
      }

    val fillHex = state.draftPathFillHex ?: if (isClosed) "#B4B4B4" else null
    val pathEl =
      VectorPathElement(
        id = newId(),
        name = if (state.activeToolMode == StudioToolMode.CURVATURE) "Curvature Path" else "Pen Path",
        x = minX,
        y = minY,
        width = boxW,
        height = boxH,
        nodes = normNodes,
        isClosed = isClosed,
        fillColorHex = fillHex,
        strokeColorHex = state.brushColorHex,
        strokeWidthDp = (state.brushStrokeWidthPx / 2f).coerceIn(1f, 20f),
      )

    val keepCurvatureActive = state.activeToolMode == StudioToolMode.CURVATURE && isClosed
    commitMutation { doc -> doc.updateActivePage { p -> p.copy(elements = p.elements + pathEl) } }
    _uiState.update {
      it.copy(
        draftPathNodes = emptyList(),
        selectedDraftNodeIndex = null,
        selectedIds = setOf(pathEl.id),
        activeToolMode = if (keepCurvatureActive) StudioToolMode.CURVATURE else StudioToolMode.SELECT,
        isDirectNodeEditing = keepCurvatureActive,
        selectedVectorNodeIndex = if (keepCurvatureActive) 0 else null,
        selectedVectorNodeIndices = if (keepCurvatureActive) setOf(0) else emptySet(),
        messageBanner = if (keepCurvatureActive) "Drag points or tap edge to reshape curve" else null,
      )
    }
  }

  private fun recomputeDraftCurvatureHandles(
    nodes: List<DraftVectorNode>,
    isClosed: Boolean,
    tension: Float = 0.22f,
  ): List<DraftVectorNode> {
    val n = nodes.size
    if (n < 2) return nodes
    return nodes.mapIndexed { idx, node ->
      if (!node.isSmooth) {
        node.copy(handleInDx = 0f, handleInDy = 0f, handleOutDx = 0f, handleOutDy = 0f)
      } else {
        val hasPrev = idx > 0 || isClosed
        val hasNext = idx < n - 1 || isClosed
        val prev =
          when {
            idx > 0 -> nodes[idx - 1]
            isClosed -> nodes[n - 1]
            else -> node
          }
        val next =
          when {
            idx < n - 1 -> nodes[idx + 1]
            isClosed -> nodes[0]
            else -> node
          }
        val dx = next.x - prev.x
        val dy = next.y - prev.y
        val span = kotlin.math.hypot(dx, dy)
        if (span <= 1e-4f) {
          node.copy(handleInDx = 0f, handleInDy = 0f, handleOutDx = 0f, handleOutDy = 0f)
        } else {
          val lenPrev = kotlin.math.hypot(node.x - prev.x, node.y - prev.y)
          val lenNext = kotlin.math.hypot(next.x - node.x, next.y - node.y)
          val totalLen = (lenPrev + lenNext).coerceAtLeast(1e-4f)
          val scaleIn = if (hasPrev && hasNext) (lenPrev / totalLen) * (tension * 2f) else tension
          val scaleOut = if (hasPrev && hasNext) (lenNext / totalLen) * (tension * 2f) else tension
          node.copy(
            handleInDx = if (hasPrev) -dx * scaleIn else 0f,
            handleInDy = if (hasPrev) -dy * scaleIn else 0f,
            handleOutDx = if (hasNext) dx * scaleOut else 0f,
            handleOutDy = if (hasNext) dy * scaleOut else 0f,
          )
        }
      }
    }
  }

  fun convertSelectedShapeToEditablePath() {
    val shape = _uiState.value.primarySelected as? ShapeElement ?: return
    convertShapeToEditablePath(shape.id, StudioToolMode.DIRECT_SELECT)
  }

  private fun buildEditablePathFromShape(shape: ShapeElement): VectorPathElement {
    val nodes = shape.toVectorNodes()
    val isClosed = !shape.shapeKind.isStrokeOnlyLineTool
    return VectorPathElement(
      id = shape.id,
      name = "${shape.name} Path",
      x = shape.x,
      y = shape.y,
      width = shape.width,
      height = shape.height,
      rotationDeg = shape.rotationDeg,
      opacity = shape.opacity,
      blendMode = shape.blendMode,
      isLocked = shape.isLocked,
      isVisible = shape.isVisible,
      groupId = shape.groupId,
      comment = shape.comment,
      linkUrl = shape.linkUrl,
      altText = shape.altText,
      animationKind = shape.animationKind,
      animationDurationMs = shape.animationDurationMs,
      flipX = shape.flipX,
      flipY = shape.flipY,
      nodes = nodes,
      isClosed = isClosed,
      fillColorHex = if (isClosed) shape.fillColorHex else null,
      gradientHexEnd = shape.gradientHexEnd,
      gradientStopsHex = shape.gradientStopsHex,
      gradientStops = shape.gradientStops,
      gradientVector = shape.gradientVector,
      gradientType = shape.gradientType,
      gradientPoints = shape.gradientPoints,
      gradientAngleDeg = shape.gradientAngleDeg,
      isRadialGradient = shape.isRadialGradient,
      strokeColorHex = if (shape.shapeKind.isStrokeOnlyLineTool) shape.fillColorHex else shape.strokeColorHex,
      strokeWidthDp = shape.strokeWidthDp,
      strokeStyle = shape.strokeStyle,
      effect = shape.effect,
    )
  }

  fun convertShapeToEditablePath(
    shapeId: String,
    nextToolMode: StudioToolMode = StudioToolMode.DIRECT_SELECT,
  ): String? {
    val doc = _uiState.value.design ?: return null
    val shape = doc.activePage.elements.firstOrNull { it.id == shapeId } as? ShapeElement ?: return null
    if (shape.isLocked || shape.isFrame) return null
    val pathEl = buildEditablePathFromShape(shape)
    commitMutation { d ->
      d.updateActivePage { p ->
        p.copy(elements = p.elements.map { el -> if (el.id == shape.id) pathEl else el })
      }
    }
    val firstNode = 0.takeIf { pathEl.nodes.isNotEmpty() }
    _uiState.update {
      it.copy(
        selectedIds = setOf(pathEl.id),
        isDirectNodeEditing = true,
        activeToolMode = nextToolMode,
        selectedVectorNodeIndex = firstNode,
        selectedVectorNodeIndices = setOfNotNull(firstNode),
      )
    }
    return pathEl.id
  }

  fun insertVectorNodeOnClosestSegment(elementId: String, artX: Float, artY: Float) {
    val doc = _uiState.value.design ?: return
    val target = doc.activePage.elements.firstOrNull { it.id == elementId } ?: return
    if (target.isLocked) return
    val pathEl =
      when (target) {
        is VectorPathElement -> target
        is ShapeElement -> if (!target.isFrame) buildEditablePathFromShape(target) else return
        else -> return
      }
    val contours = CompoundPathEditorHelper.getEditableContours(pathEl)
    if (contours.isEmpty()) return

    val cx = pathEl.x + pathEl.width / 2f
    val cy = pathEl.y + pathEl.height / 2f
    val rad = Math.toRadians((-pathEl.rotationDeg).toDouble())
    val dx = artX - cx
    val dy = artY - cy
    val localX = cx + (dx * cos(rad) - dy * sin(rad)).toFloat()
    val localY = cy + (dx * sin(rad) + dy * cos(rad)).toFloat()
    val fx = (localX - pathEl.x) / pathEl.width.coerceAtLeast(1f)
    val fy = (localY - pathEl.y) / pathEl.height.coerceAtLeast(1f)

    val (updatedContours, insertAt) =
      CompoundPathEditorHelper.insertNodeOnClosestSegment(
        contours = contours,
        fx = fx,
        fy = fy,
        width = pathEl.width,
        height = pathEl.height,
      ) ?: return
    val updatedPath =
      CompoundPathEditorHelper.applyContoursToPath(
        pathEl = pathEl,
        contours = updatedContours,
        normalizeBounds = true,
      )
    commitMutation { d ->
      d.updateActivePage { p ->
        p.copy(elements = p.elements.map { el -> if (el.id == pathEl.id) updatedPath else el })
      }
    }
    _uiState.update {
      it.copy(
        selectedIds = setOf(pathEl.id),
        isDirectNodeEditing = true,
        selectedVectorNodeIndex = insertAt,
        selectedVectorNodeIndices = setOf(insertAt),
        messageBanner = "Added anchor point",
      )
    }
  }

  /**
   * Inserts a smooth anchor point on the closest sampled cubic Bezier segment of [elementId]
   * and returns the inserted node index so the Curvature Tool can drag it in the same gesture.
   */
  fun insertCurvatureNodeOnCurve(elementId: String, artX: Float, artY: Float): Int? {
    val doc = _uiState.value.design ?: return null
    val pathEl = doc.activePage.elements.firstOrNull { it.id == elementId } as? VectorPathElement ?: return null
    if (pathEl.isLocked || pathEl.nodes.size < 2) return null

    val cx = pathEl.x + pathEl.width / 2f
    val cy = pathEl.y + pathEl.height / 2f
    val rad = Math.toRadians((-pathEl.rotationDeg).toDouble())
    val dx = artX - cx
    val dy = artY - cy
    val localX = cx + (dx * cos(rad) - dy * sin(rad)).toFloat()
    val localY = cy + (dx * sin(rad) + dy * cos(rad)).toFloat()
    val w = pathEl.width.coerceAtLeast(1f)
    val h = pathEl.height.coerceAtLeast(1f)
    val fx = (localX - pathEl.x) / w
    val fy = (localY - pathEl.y) / h

    val segCount = if (pathEl.isClosed) pathEl.nodes.size else pathEl.nodes.lastIndex
    var bestIdx = 0
    var bestT = 0.5f
    var bestDistSq = Float.POSITIVE_INFINITY
    val samples = 16
    for (i in 0 until segCount) {
      val a = pathEl.nodes[i]
      val b = pathEl.nodes[(i + 1) % pathEl.nodes.size]
      val x0 = a.xFraction
      val y0 = a.yFraction
      val x1 = x0 + a.handleOutDx
      val y1 = y0 + a.handleOutDy
      val x3 = b.xFraction
      val y3 = b.yFraction
      val x2 = x3 + b.handleInDx
      val y2 = y3 + b.handleInDy
      for (s in 1 until samples) {
        val t = s.toFloat() / samples.toFloat()
        val mt = 1f - t
        val px = mt * mt * mt * x0 + 3f * mt * mt * t * x1 + 3f * mt * t * t * x2 + t * t * t * x3
        val py = mt * mt * mt * y0 + 3f * mt * mt * t * y1 + 3f * mt * t * t * y2 + t * t * t * y3
        val ddx = (fx - px) * w
        val ddy = (fy - py) * h
        val dSq = ddx * ddx + ddy * ddy
        if (dSq < bestDistSq) {
          bestDistSq = dSq
          bestIdx = i
          bestT = t
        }
      }
    }

    val list = pathEl.nodes.toMutableList()
    val a = list[bestIdx]
    val b = list[(bestIdx + 1) % list.size]
    val x0 = a.xFraction
    val y0 = a.yFraction
    val x1 = x0 + a.handleOutDx
    val y1 = y0 + a.handleOutDy
    val x3 = b.xFraction
    val y3 = b.yFraction
    val x2 = x3 + b.handleInDx
    val y2 = y3 + b.handleInDy
    val mt = 1f - bestT
    val qx = mt * mt * mt * x0 + 3f * mt * mt * bestT * x1 + 3f * mt * bestT * bestT * x2 + bestT * bestT * bestT * x3
    val qy = mt * mt * mt * y0 + 3f * mt * mt * bestT * y1 + 3f * mt * bestT * bestT * y2 + bestT * bestT * bestT * y3
    val insertAt = bestIdx + 1
    list.add(insertAt, VectorAnchorNode(xFraction = qx, yFraction = qy, isSmooth = true))
    val recomputed = recomputeCurvatureHandles(list, pathEl.isClosed)
    val updatedPath = tightlyNormalizedVectorPath(pathEl.copy(nodes = recomputed))
    commitMutation { d ->
      d.updateActivePage { p ->
        p.copy(elements = p.elements.map { el -> if (el.id == pathEl.id) updatedPath else el })
      }
    }
    _uiState.update {
      it.copy(
        selectedIds = setOf(pathEl.id),
        isDirectNodeEditing = true,
        selectedVectorNodeIndex = insertAt,
        selectedVectorNodeIndices = setOf(insertAt),
      )
    }
    return insertAt
  }

  fun deleteVectorNodeAt(elementId: String, nodeIndex: Int) {
    deleteVectorNodes(elementId, setOf(nodeIndex))
  }

  fun deleteVectorNodes(elementId: String, nodeIndices: Set<Int>) {
    val pathEl = _uiState.value.design?.activePage?.elements?.firstOrNull { it.id == elementId } as? VectorPathElement ?: return
    if (pathEl.isLocked || nodeIndices.isEmpty()) return
    val contours = CompoundPathEditorHelper.getEditableContours(pathEl)
    if (contours.isEmpty()) return
    val nextContours = CompoundPathEditorHelper.deleteNodes(contours, nodeIndices)
    if (nextContours == null) {
      _uiState.update { it.copy(messageBanner = "Path contour needs at least 2 anchor points") }
      return
    }
    val updated = CompoundPathEditorHelper.applyContoursToPath(pathEl, nextContours, normalizeBounds = true)
    val remainingCount = CompoundPathEditorHelper.getFlatNodes(updated).size
    val fallbackIdx = ((nodeIndices.minOrNull() ?: 0) - 1).coerceIn(0, (remainingCount - 1).coerceAtLeast(0))
      .takeIf { remainingCount > 0 }
    commitMutation { d ->
      d.updateActivePage { p ->
        p.copy(elements = p.elements.map { el -> if (el.id == elementId) updated else el })
      }
    }
    _uiState.update {
      it.copy(
        selectedIds = setOf(elementId),
        isDirectNodeEditing = true,
        selectedVectorNodeIndex = fallbackIdx,
        selectedVectorNodeIndices = setOfNotNull(fallbackIdx),
        messageBanner = if (nodeIndices.size > 1) "Deleted ${nodeIndices.size} anchor points" else "Deleted anchor point",
      )
    }
  }

  fun toggleVectorNodeSmoothAt(elementId: String, nodeIndex: Int) {
    val pathEl = _uiState.value.design?.activePage?.elements?.firstOrNull { it.id == elementId } as? VectorPathElement ?: return
    if (pathEl.isLocked) return
    val contours = CompoundPathEditorHelper.getEditableContours(pathEl)
    if (contours.isEmpty()) return
    val (nextContours, nextSmooth) = CompoundPathEditorHelper.toggleNodeSmooth(contours, nodeIndex) ?: return
    val updated = CompoundPathEditorHelper.applyContoursToPath(pathEl, nextContours, normalizeBounds = true)
    commitMutation { d ->
      d.updateActivePage { p ->
        p.copy(elements = p.elements.map { el -> if (el.id == elementId) updated else el })
      }
    }
    _uiState.update {
      it.copy(
        selectedIds = setOf(elementId),
        isDirectNodeEditing = true,
        selectedVectorNodeIndex = nodeIndex,
        selectedVectorNodeIndices = setOf(nodeIndex),
        messageBanner = if (nextSmooth) "Converted to Smooth point" else "Converted to Corner point",
      )
    }
  }

  private var liquifyTickCounter: Int = 0

  /** Ensures an element is a geometry-preserving subdivided VectorPathElement ready for Illustrator-style Liquify / Warp brushes. */
  fun prepareElementForLiquifyLive(elementId: String): String? {
    val doc = _uiState.value.design ?: return null
    val el = doc.activePage.elements.firstOrNull { it.id == elementId } ?: return null
    if (el.isLocked) return null
    val basePath =
      when (el) {
        is VectorPathElement -> if (el.compoundSvgPath.isNullOrBlank()) el else return null
        is ShapeElement -> if (!el.isFrame) buildEditablePathFromShape(el) else return null
        else -> return null
      }
    liquifyTickCounter = 0
    val detail = _uiState.value.liquifyDetailLevel.coerceIn(1f, 10f)
    val targetCount = (52 + (detail * 10f).toInt()).coerceIn(60, 160)
    val richNodes =
      subdivideNodesForLiquify(
        nodes = basePath.nodes,
        isClosed = basePath.isClosed,
        width = basePath.width,
        height = basePath.height,
        targetCount = targetCount,
      )
    val richPath = basePath.copy(nodes = richNodes)
    updateSingleElementLive(elementId) { richPath }
    return richPath.id
  }

  /**
   * Exact de Casteljau cubic Bézier subdivision: splits segments proportionally to arc length
   * while keeping straight lines straight, sharp corners sharp, and curved segments mathematically identical.
   */
  private fun subdivideNodesForLiquify(
    nodes: List<VectorAnchorNode>,
    isClosed: Boolean,
    width: Float,
    height: Float,
    targetCount: Int,
  ): List<VectorAnchorNode> {
    if (nodes.size >= targetCount || nodes.size < 2) return nodes
    val segCount = if (isClosed) nodes.size else nodes.lastIndex
    val w = width.coerceAtLeast(1f)
    val h = height.coerceAtLeast(1f)
    val segLengths = FloatArray(segCount)
    var totalLen = 0f
    for (i in 0 until segCount) {
      val a = nodes[i]
      val b = nodes[(i + 1) % nodes.size]
      val hasCurve =
        abs(a.handleOutDx) > 1e-4f || abs(a.handleOutDy) > 1e-4f ||
          abs(b.handleInDx) > 1e-4f || abs(b.handleInDy) > 1e-4f
      val chord = kotlin.math.hypot((b.xFraction - a.xFraction) * w, (b.yFraction - a.yFraction) * h)
      val est =
        if (hasCurve) {
          val p0x = a.xFraction * w
          val p0y = a.yFraction * h
          val p1x = (a.xFraction + a.handleOutDx) * w
          val p1y = (a.yFraction + a.handleOutDy) * h
          val p2x = (b.xFraction + b.handleInDx) * w
          val p2y = (b.yFraction + b.handleInDy) * h
          val p3x = b.xFraction * w
          val p3y = b.yFraction * h
          val net =
            kotlin.math.hypot(p1x - p0x, p1y - p0y) +
              kotlin.math.hypot(p2x - p1x, p2y - p1y) +
              kotlin.math.hypot(p3x - p2x, p3y - p2y)
          (chord + net) * 0.5f
        } else chord
      segLengths[i] = est.coerceAtLeast(1f)
      totalLen += segLengths[i]
    }
    totalLen = totalLen.coerceAtLeast(1f)

    val out = ArrayList<VectorAnchorNode>(targetCount + 16)

    // Build exact split pieces per segment, tracking updated incoming/outgoing handles cleanly
    val segInHandles = Array(nodes.size) { i -> Pair(nodes[i].handleInDx, nodes[i].handleInDy) }
    val segOutHandles = Array(nodes.size) { i -> Pair(nodes[i].handleOutDx, nodes[i].handleOutDy) }

    val pieces = ArrayList<List<VectorAnchorNode>>(segCount)
    for (i in 0 until segCount) {
      val a = nodes[i]
      val b = nodes[(i + 1) % nodes.size]
      val splits = max(1, ((segLengths[i] / totalLen) * targetCount).toInt().coerceIn(1, 32))
      val segPieces = splitCubicSegmentExact(a, b, splits)
      // First anchor keeps original handleIn from `a`, updated handleOut from split
      segOutHandles[i] = Pair(segPieces.first().handleOutDx, segPieces.first().handleOutDy)
      val nextIdx = (i + 1) % nodes.size
      segInHandles[nextIdx] = Pair(segPieces.last().handleInDx, segPieces.last().handleInDy)
      pieces.add(segPieces)
    }

    for (i in 0 until segCount) {
      val origA = nodes[i]
      val segPieces = pieces[i]
      out.add(
        origA.copy(
          handleInDx = segInHandles[i].first,
          handleInDy = segInHandles[i].second,
          handleOutDx = segOutHandles[i].first,
          handleOutDy = segOutHandles[i].second,
        ),
      )
      // Interior newly created anchors preserve exact curvature and smoothness
      for (k in 1 until segPieces.lastIndex) {
        out.add(segPieces[k])
      }
    }
    if (!isClosed) {
      val lastIdx = nodes.lastIndex
      val lastOrig = nodes[lastIdx]
      out.add(
        lastOrig.copy(
          handleInDx = segInHandles[lastIdx].first,
          handleInDy = segInHandles[lastIdx].second,
          handleOutDx = lastOrig.handleOutDx,
          handleOutDy = lastOrig.handleOutDy,
        ),
      )
    }
    return out
  }

  /**
   * Splits cubic segment from [a] to [b] into [parts] equal-parameter exact sub-segments
   * using repeated de Casteljau subdivision. Returns [parts + 1] nodes.
   */
  private fun splitCubicSegmentExact(
    a: VectorAnchorNode,
    b: VectorAnchorNode,
    parts: Int,
  ): List<VectorAnchorNode> {
    if (parts <= 1) return listOf(a, b)
    val isCurved =
      abs(a.handleOutDx) > 1e-4f || abs(a.handleOutDy) > 1e-4f ||
        abs(b.handleInDx) > 1e-4f || abs(b.handleInDy) > 1e-4f
    var p0x = a.xFraction; var p0y = a.yFraction
    var p1x = p0x + a.handleOutDx; var p1y = p0y + a.handleOutDy
    var p3x = b.xFraction; var p3y = b.yFraction
    var p2x = p3x + b.handleInDx; var p2y = p3y + b.handleInDy

    val result = ArrayList<VectorAnchorNode>(parts + 1)
    var prevOutDx = 0f
    var prevOutDy = 0f
    var prevInDx = a.handleInDx
    var prevInDy = a.handleInDy

    for (step in 0 until parts) {
      val remaining = parts - step
      if (remaining == 1) {
        val outDx = if (isCurved) p1x - p0x else 0f
        val outDy = if (isCurved) p1y - p0y else 0f
        result.add(
          VectorAnchorNode(
            xFraction = p0x,
            yFraction = p0y,
            handleInDx = prevInDx,
            handleInDy = prevInDy,
            handleOutDx = outDx,
            handleOutDy = outDy,
            isSmooth = if (step == 0) a.isSmooth else isCurved,
          ),
        )
        prevInDx = if (isCurved) p2x - p3x else 0f
        prevInDy = if (isCurved) p2y - p3y else 0f
        result.add(
          VectorAnchorNode(
            xFraction = p3x,
            yFraction = p3y,
            handleInDx = prevInDx,
            handleInDy = prevInDy,
            handleOutDx = b.handleOutDx,
            handleOutDy = b.handleOutDy,
            isSmooth = b.isSmooth,
          ),
        )
        break
      }
      val t = 1f / remaining.toFloat()
      val mt = 1f - t
      val q0x = p0x * mt + p1x * t; val q0y = p0y * mt + p1y * t
      val q1x = p1x * mt + p2x * t; val q1y = p1y * mt + p2y * t
      val q2x = p2x * mt + p3x * t; val q2y = p2y * mt + p3y * t
      val r0x = q0x * mt + q1x * t; val r0y = q0y * mt + q1y * t
      val r1x = q1x * mt + q2x * t; val r1y = q1y * mt + q2y * t
      val sx = r0x * mt + r1x * t; val sy = r0y * mt + r1y * t

      prevOutDx = if (isCurved) q0x - p0x else 0f
      prevOutDy = if (isCurved) q0y - p0y else 0f
      result.add(
        VectorAnchorNode(
          xFraction = p0x,
          yFraction = p0y,
          handleInDx = prevInDx,
          handleInDy = prevInDy,
          handleOutDx = prevOutDx,
          handleOutDy = prevOutDy,
          isSmooth = if (step == 0) a.isSmooth else isCurved,
        ),
      )
      prevInDx = if (isCurved) r0x - sx else 0f
      prevInDy = if (isCurved) r0y - sy else 0f
      p0x = sx; p0y = sy
      p1x = r1x; p1y = r1y
      p2x = q2x; p2y = q2y
    }
    return result
  }

  /**
   * Adaptively splits segments overlapping the brush ellipse if they stretched too long
   * (prevents Twirl spirals, Pucker spikes, and Bloat lobes from flattening into jagged chords).
   */
  private fun refineSegmentsNearBrush(
    nodes: List<VectorAnchorNode>,
    isClosed: Boolean,
    pathX: Float,
    pathY: Float,
    w: Float,
    h: Float,
    brushLocalX: Float,
    brushLocalY: Float,
    rx: Float,
    ry: Float,
    cosB: Float,
    sinB: Float,
    maxEdgeArtPx: Float,
    maxTotalNodes: Int,
    checkAngularSpan: Boolean = false,
  ): List<VectorAnchorNode> {
    if (nodes.size < 2 || nodes.size >= maxTotalNodes) return nodes
    val segCount = if (isClosed) nodes.size else nodes.lastIndex
    var anySplit = false
    val needsSplit = BooleanArray(segCount)
    val maxDistRatio = 1.25f
    val maxCosAngle = cos(0.32).toFloat() // ~18 degrees per segment for silky-smooth round spirals
    for (i in 0 until segCount) {
      val a = nodes[i]
      val b = nodes[(i + 1) % nodes.size]
      val ax = pathX + a.xFraction * w
      val ay = pathY + a.yFraction * h
      val bx = pathX + b.xFraction * w
      val by = pathY + b.yFraction * h
      val adx = ax - brushLocalX
      val ady = ay - brushLocalY
      val bdx = bx - brushLocalX
      val bdy = by - brushLocalY
      val aIn = ellipseNormDist(adx, ady, rx, ry, cosB, sinB) < maxDistRatio
      val bIn = ellipseNormDist(bdx, bdy, rx, ry, cosB, sinB) < maxDistRatio
      val mx = (ax + bx) * 0.5f
      val my = (ay + by) * 0.5f
      val mIn = ellipseNormDist(mx - brushLocalX, my - brushLocalY, rx, ry, cosB, sinB) < maxDistRatio
      if (!(aIn || bIn || mIn)) continue

      val edgeLen = kotlin.math.hypot(bx - ax, by - ay)
      val tooLong = edgeLen > maxEdgeArtPx
      var tooCurved = false
      if (checkAngularSpan && !tooLong && edgeLen > 2.5f) {
        val lenA = kotlin.math.hypot(adx, ady)
        val lenB = kotlin.math.hypot(bdx, bdy)
        if (lenA > 2f && lenB > 2f) {
          val dot = (adx * bdx + ady * bdy) / (lenA * lenB)
          if (dot < maxCosAngle) tooCurved = true
        }
      }
      if (tooLong || tooCurved) {
        needsSplit[i] = true
        anySplit = true
      }
    }
    if (!anySplit) return nodes

    val newNodes = ArrayList<VectorAnchorNode>(nodes.size + 24)
    val segIn = Array(nodes.size) { i -> Pair(nodes[i].handleInDx, nodes[i].handleInDy) }
    val segOut = Array(nodes.size) { i -> Pair(nodes[i].handleOutDx, nodes[i].handleOutDy) }
    val midLists = Array<VectorAnchorNode?>(segCount) { null }
    var budget = (maxTotalNodes - nodes.size).coerceAtLeast(0)

    for (i in 0 until segCount) {
      if (!needsSplit[i] || budget <= 0) continue
      val a = nodes[i]
      val b = nodes[(i + 1) % nodes.size]
      val parts = splitCubicSegmentExact(a, b, 2)
      segOut[i] = Pair(parts[0].handleOutDx, parts[0].handleOutDy)
      val nextIdx = (i + 1) % nodes.size
      segIn[nextIdx] = Pair(parts[2].handleInDx, parts[2].handleInDy)
      midLists[i] = parts[1]
      budget--
    }
    for (i in 0 until segCount) {
      val origA = nodes[i]
      newNodes.add(
        origA.copy(
          handleInDx = segIn[i].first,
          handleInDy = segIn[i].second,
          handleOutDx = segOut[i].first,
          handleOutDy = segOut[i].second,
        ),
      )
      midLists[i]?.let { newNodes.add(it) }
    }
    if (!isClosed) {
      val lastIdx = nodes.lastIndex
      val lastOrig = nodes[lastIdx]
      newNodes.add(
        lastOrig.copy(
          handleInDx = segIn[lastIdx].first,
          handleInDy = segIn[lastIdx].second,
        ),
      )
    }
    return newNodes
  }

  private fun ellipseNormDist(
    dx: Float,
    dy: Float,
    rx: Float,
    ry: Float,
    cosB: Float,
    sinB: Float,
  ): Float {
    val bx = dx * cosB + dy * sinB
    val by = -dx * sinB + dy * cosB
    val nx = bx / rx
    val ny = by / ry
    return sqrt(nx * nx + ny * ny)
  }

  fun applyLiquifyBrush(
    elementId: String,
    mode: StudioToolMode,
    artCurX: Float,
    artCurY: Float,
    deltaArtX: Float,
    deltaArtY: Float,
    brushRadiusArt: Float,
  ) {
    val st = _uiState.value
    val intensity = (st.liquifyIntensityPct / 55f).coerceIn(0.18f, 2.0f)
    val detail = st.liquifyDetailLevel.coerceIn(1f, 10f)
    val complexity = st.liquifyComplexity.coerceIn(1, 10)
    val affectAnchors = st.liquifyAffectAnchors
    val affectIn = st.liquifyAffectInHandles
    val affectOut = st.liquifyAffectOutHandles
    if (!affectAnchors && !affectIn && !affectOut) return

    // Preserve elliptical aspect ratio relative to the live canvas-scaled brushRadiusArt
    val baseSizeDp = st.liquifyBrushSizeDp.coerceAtLeast(1f)
    val aspectW = (st.liquifyBrushWidthDp / baseSizeDp).coerceIn(0.35f, 3.0f)
    val aspectH = (st.liquifyBrushHeightDp / baseSizeDp).coerceIn(0.35f, 3.0f)
    val brushAngleRad = Math.toRadians(st.liquifyBrushAngleDeg.toDouble())
    val cosB = cos(brushAngleRad).toFloat()
    val sinB = sin(brushAngleRad).toFloat()
    val tick = ++liquifyTickCounter

    updateSingleElementLive(elementId) { el ->
      val pathEl = el as? VectorPathElement ?: return@updateSingleElementLive el
      if (pathEl.nodes.isEmpty() || !pathEl.compoundSvgPath.isNullOrBlank()) return@updateSingleElementLive el

      val cx = pathEl.x + pathEl.width / 2f
      val cy = pathEl.y + pathEl.height / 2f
      val radNeg = Math.toRadians((-pathEl.rotationDeg).toDouble())
      val cosR = cos(radNeg).toFloat()
      val sinR = sin(radNeg).toFloat()

      val dcx = artCurX - cx
      val dcy = artCurY - cy
      val brushLocalX = cx + (dcx * cosR - dcy * sinR)
      val brushLocalY = cy + (dcx * sinR + dcy * cosR)
      val deltaLocalX = deltaArtX * cosR - deltaArtY * sinR
      val deltaLocalY = deltaArtX * sinR + deltaArtY * cosR

      val w = pathEl.width.coerceAtLeast(1f)
      val h = pathEl.height.coerceAtLeast(1f)
      val rBase = brushRadiusArt.coerceAtLeast(20f)
      val rx = (rBase * aspectW).coerceAtLeast(16f)
      val ry = (rBase * aspectH).coerceAtLeast(16f)
      val rEff = (rx + ry) * 0.5f
      val isClosed = pathEl.isClosed

      // Dynamically refine stretched or sharply curving edges inside the brush so spirals/lobes stay completely round
      val isTwirl = mode == StudioToolMode.TWIRL_TOOL
      val isWarp = mode == StudioToolMode.WARP_TOOL
      val isBloat = mode == StudioToolMode.BLOAT_TOOL
      val maxSegLen =
        when {
          isTwirl -> (kotlin.math.min(rx, ry) * 0.12f).coerceIn(4f, 10f)
          isWarp || isBloat -> (kotlin.math.min(rx, ry) * 0.16f).coerceIn(5f, 13f)
          else -> (kotlin.math.min(rx, ry) * (0.20f - detail * 0.011f)).coerceIn(5f, 16f)
        }
      var nodes = pathEl.nodes
      val passes = if (isTwirl || isWarp || isBloat) 2 else 1
      for (p in 0 until passes) {
        nodes =
          refineSegmentsNearBrush(
            nodes = nodes,
            isClosed = isClosed,
            pathX = pathEl.x,
            pathY = pathEl.y,
            w = w,
            h = h,
            brushLocalX = brushLocalX,
            brushLocalY = brushLocalY,
            rx = rx,
            ry = ry,
            cosB = cosB,
            sinB = sinB,
            maxEdgeArtPx = maxSegLen,
            maxTotalNodes = 2200,
            checkAngularSpan = isTwirl,
          )
      }
      val count = nodes.size

      // Cumulative arc length for uniform Scallop / Crystallize / Wrinkle waves independent of node density
      val arcS = FloatArray(count)
      for (i in 1 until count) {
        val prev = nodes[i - 1]
        val cur = nodes[i]
        arcS[i] = arcS[i - 1] + kotlin.math.hypot((cur.xFraction - prev.xFraction) * w, (cur.yFraction - prev.yFraction) * h)
      }

      // Compute smooth elliptical weight with zero slope at the edge (eliminates hard kinks at boundary)
      fun smoothWeight(px: Float, py: Float): Float {
        val eDist = ellipseNormDist(px - brushLocalX, py - brushLocalY, rx, ry, cosB, sinB)
        if (eDist >= 1f) return 0f
        val f = 1f - eDist
        return f * f * (3f - 2f * f)
      }

      // Helper mapping any point (anchor or absolute handle) through the continuous deformation field
      fun deformPoint(
        px: Float,
        py: Float,
        normX: Float,
        normY: Float,
        tanX: Float,
        tanY: Float,
        sArc: Float,
        isHandle: Boolean,
      ): Pair<Float, Float> {
        val wt = smoothWeight(px, py)
        if (wt <= 0f) return Pair(px, py)
        val dx = px - brushLocalX
        val dy = py - brushLocalY
        val dist = sqrt(dx * dx + dy * dy)
        val ux = if (dist > 0.001f) dx / dist else normX
        val uy = if (dist > 0.001f) dy / dist else normY

        return when (mode) {
          StudioToolMode.WARP_TOOL -> {
            val push = wt * (1.15f * intensity)
            Pair(px + deltaLocalX * push, py + deltaLocalY * push)
          }
          StudioToolMode.TWIRL_TOOL -> {
            // Smooth CCW vortex swirl matching Adobe Illustrator's Twirl Tool
            val angleRad = -wt * 0.38f * intensity
            val c = cos(angleRad)
            val s = sin(angleRad)
            Pair(
              brushLocalX + (dx * c - dy * s),
              brushLocalY + (dx * s + dy * c),
            )
          }
          StudioToolMode.PUCKER_TOOL -> {
            val pull = (wt * 0.22f * intensity).coerceAtMost(0.60f)
            val follow = if (deltaLocalX != 0f || deltaLocalY != 0f) wt * 1.0f * intensity else 0f
            Pair(
              px - dx * pull + deltaLocalX * follow,
              py - dy * pull + deltaLocalY * follow,
            )
          }
          StudioToolMode.BLOAT_TOOL -> {
            val pushDist = wt * rEff * 0.11f * intensity
            Pair(px + ux * pushDist, py + uy * pushDist)
          }
          StudioToolMode.SCALLOP_TOOL -> {
            val waveLen = (rEff / (3.0f + complexity * 0.85f)).coerceAtLeast(5f)
            val phase = (sArc / waveLen) * Math.PI.toFloat() * 2f
            val wave = sin(phase)
            val arch = kotlin.math.abs(wave)
            val ridge = sin(phase * 2.3f + tick * 0.15f) * 0.25f
            val radialBias = if (isHandle) -1.0f else -0.60f
            val amp = rEff * wt * 0.105f * intensity
            val outDisp = (arch - 0.32f + ridge) * amp
            val cuspPull = (1f - arch) * amp * (if (isHandle) 0.88f else 0.55f)
            Pair(
              px + (normX * outDisp * (0.50f + detail * 0.06f)) + (ux * (radialBias * cuspPull)),
              py + (normY * outDisp * (0.50f + detail * 0.06f)) + (uy * (radialBias * cuspPull)),
            )
          }
          StudioToolMode.CRYSTALLIZE_TOOL -> {
            val waveLen = (rEff / (3.2f + complexity * 0.90f)).coerceAtLeast(5f)
            val bucket = kotlin.math.floor((sArc / waveLen).toDouble()).toInt()
            val hash = kotlin.math.abs(sin(bucket * 12.9898f + complexity * 4.1414f))
            val isSpike = bucket % 2 == 0
            val spikeDir = if (isSpike) 1.25f else -0.85f
            val amp = rEff * wt * (0.13f + detail * 0.018f) * intensity * (0.65f + 0.75f * hash)
            val dirX = normX * 0.76f + ux * 0.24f
            val dirY = normY * 0.76f + uy * 0.24f
            Pair(px + dirX * amp * spikeDir, py + dirY * amp * spikeDir)
          }
          StudioToolMode.WRINKLE_TOOL -> {
            val freqBase = (0.20f + detail * 0.055f + complexity * 0.025f)
            val hSeed = if (isHandle) 1.9f else 0f
            val nWave =
              sin(sArc * freqBase + tick * 0.16f + hSeed) * 0.55f +
                cos(sArc * (freqBase * 2.3f) - brushLocalX * 0.09f + hSeed * 1.4f) * 0.45f
            val tWave =
              sin(sArc * (freqBase * 1.7f) + brushLocalY * 0.09f - hSeed) * 0.35f
            val ampN = rEff * wt * (if (isHandle) 0.045f else 0.032f) * intensity
            val ampT = rEff * wt * 0.016f * intensity
            Pair(
              px + normX * (nWave * ampN) + tanX * (tWave * ampT),
              py + normY * (nWave * ampN) + tanY * (tWave * ampT),
            )
          }
          else -> Pair(px, py)
        }
      }

      val touched = BooleanArray(count)
      val deformed =
        nodes.mapIndexed { idx, n ->
          val nx = pathEl.x + n.xFraction * w
          val ny = pathEl.y + n.yFraction * h
          val absInX = nx + n.handleInDx * w
          val absInY = ny + n.handleInDy * h
          val absOutX = nx + n.handleOutDx * w
          val absOutY = ny + n.handleOutDy * h

          val wAnchor = smoothWeight(nx, ny)
          val wIn = smoothWeight(absInX, absInY)
          val wOut = smoothWeight(absOutX, absOutY)
          if (wAnchor <= 0f && wIn <= 0f && wOut <= 0f) {
            n
          } else {
            touched[idx] = wAnchor > 0.005f
            val prevN = nodes[if (idx > 0) idx - 1 else if (isClosed) count - 1 else idx]
            val nextN = nodes[if (idx < count - 1) idx + 1 else if (isClosed) 0 else idx]
            var tx = (nextN.xFraction - prevN.xFraction) * w
            var ty = (nextN.yFraction - prevN.yFraction) * h
            val tLen = sqrt(tx * tx + ty * ty)
            if (tLen > 0.001f) {
              tx /= tLen
              ty /= tLen
            } else {
              val dx = nx - brushLocalX
              val dy = ny - brushLocalY
              val d = sqrt(dx * dx + dy * dy).coerceAtLeast(0.001f)
              tx = -dy / d
              ty = dx / d
            }
            val normX = -ty
            val normY = tx
            val sArc = arcS[idx]

            val (newAx, newAy) =
              if (affectAnchors && wAnchor > 0f) {
                deformPoint(nx, ny, normX, normY, tx, ty, sArc, isHandle = false)
              } else Pair(nx, ny)

            var newHInX = n.handleInDx * w
            var newHInY = n.handleInDy * h
            var newHOutX = n.handleOutDx * w
            var newHOutY = n.handleOutDy * h
            var nextSmooth = n.isSmooth

            if (mode == StudioToolMode.CRYSTALLIZE_TOOL && wAnchor > 0.08f) {
              if (affectIn) {
                newHInX = 0f
                newHInY = 0f
              }
              if (affectOut) {
                newHOutX = 0f
                newHOutY = 0f
              }
              nextSmooth = false
            } else if (!isTwirl && mode != StudioToolMode.BLOAT_TOOL && mode != StudioToolMode.WARP_TOOL) {
              if (affectIn && (wIn > 0f || wAnchor > 0f)) {
                val (dxIn, dyIn) = deformPoint(absInX, absInY, normX, normY, tx, ty, sArc - 4f, isHandle = true)
                newHInX = dxIn - newAx
                newHInY = dyIn - newAy
              }
              if (affectOut && (wOut > 0f || wAnchor > 0f)) {
                val (dxOut, dyOut) = deformPoint(absOutX, absOutY, normX, normY, tx, ty, sArc + 4f, isHandle = true)
                newHOutX = dxOut - newAx
                newHOutY = dyOut - newAy
              }
              if (mode == StudioToolMode.SCALLOP_TOOL && wAnchor > 0.05f) {
                nextSmooth = false
              }
            }

            n.copy(
              xFraction = (newAx - pathEl.x) / w,
              yFraction = (newAy - pathEl.y) / h,
              handleInDx = newHInX / w,
              handleInDy = newHInY / h,
              handleOutDx = newHOutX / w,
              handleOutDy = newHOutY / h,
              isSmooth = nextSmooth,
            )
          }
        }

      // Local chord-proportional Catmull-Rom smooth handle pass ONLY on touched nodes inside the brush:
      // Guarantees silky-smooth round circular spirals on both circles AND straight-edged shapes (rectangles/triangles/stars)
      // while leaving all corners and segments outside the brush 100% untouched.
      val finalNodes =
        if (isTwirl || mode == StudioToolMode.BLOAT_TOOL || mode == StudioToolMode.WARP_TOOL) {
          val smoothed = deformed.toMutableList()
          for (idx in 0 until count) {
            if (!touched[idx]) continue
            if (!isClosed && (idx == 0 || idx == count - 1)) continue
            val prevIdx = if (idx > 0) idx - 1 else count - 1
            val nextIdx = if (idx < count - 1) idx + 1 else 0
            val cur = deformed[idx]
            val prev = deformed[prevIdx]
            val next = deformed[nextIdx]
            val cxN = cur.xFraction * w
            val cyN = cur.yFraction * h
            val pxN = prev.xFraction * w
            val pyN = prev.yFraction * h
            val nxN = next.xFraction * w
            val nyN = next.yFraction * h
            val chordX = nxN - pxN
            val chordY = nyN - pyN
            val chordLen = sqrt(chordX * chordX + chordY * chordY)
            if (chordLen < 0.001f) continue
            val dirX = chordX / chordLen
            val dirY = chordY / chordLen
            val distIn = kotlin.math.hypot(cxN - pxN, cyN - pyN)
            val distOut = kotlin.math.hypot(nxN - cxN, nyN - cyN)
            val lenIn = (distIn * 0.33f).coerceAtMost(distIn * 0.45f)
            val lenOut = (distOut * 0.33f).coerceAtMost(distOut * 0.45f)
            smoothed[idx] =
              cur.copy(
                handleInDx = if (affectIn) (-dirX * lenIn) / w else cur.handleInDx,
                handleInDy = if (affectIn) (-dirY * lenIn) / h else cur.handleInDy,
                handleOutDx = if (affectOut) (dirX * lenOut) / w else cur.handleOutDx,
                handleOutDy = if (affectOut) (dirY * lenOut) / h else cur.handleOutDy,
                isSmooth = true,
              )
          }
          smoothed
        } else {
          deformed
        }

      // Do NOT normalize bounds mid-drag — that caused drift/jitter; commitVectorNodeGesture normalizes once on release.
      pathEl.copy(nodes = finalNodes)
    }
  }

  fun selectVectorNode(index: Int?) {
    _uiState.update {
      it.copy(
        selectedVectorNodeIndex = index,
        selectedVectorNodeIndices = if (index != null) setOf(index) else emptySet(),
      )
    }
  }

  fun selectVectorNodes(indices: Set<Int>) {
    _uiState.update {
      it.copy(
        selectedVectorNodeIndices = indices,
        selectedVectorNodeIndex = indices.lastOrNull(),
      )
    }
  }

  fun dragVectorNode(elementId: String, nodeIndex: Int, artX: Float, artY: Float) {
    val isCurvature = _uiState.value.activeToolMode == StudioToolMode.CURVATURE
    updateSingleElementLive(elementId) { el ->
      val pathEl = el as? VectorPathElement ?: return@updateSingleElementLive el
      val contours = CompoundPathEditorHelper.getEditableContours(pathEl)
      val loc = CompoundPathEditorHelper.locateGlobalIndex(contours, nodeIndex) ?: return@updateSingleElementLive el
      val (ci, li) = loc
      val contour = contours[ci]
      val fx = (artX - pathEl.x) / pathEl.width.coerceAtLeast(1f)
      val fy = (artY - pathEl.y) / pathEl.height.coerceAtLeast(1f)
      val updated = contour.nodes.toMutableList()
      updated[li] = updated[li].copy(xFraction = fx, yFraction = fy)
      val finalNodes = if (isCurvature && contours.size == 1) recomputeCurvatureHandles(updated, contour.isClosed) else updated
      val nextContours = contours.toMutableList()
      nextContours[ci] = contour.copy(nodes = finalNodes)
      // Do NOT normalize bounds mid-drag — commitVectorNodeGesture normalizes once cleanly on release.
      CompoundPathEditorHelper.applyContoursToPath(pathEl, nextContours, normalizeBounds = false)
    }
  }

  fun dragVectorNodesByDelta(elementId: String, nodeIndices: Set<Int>, deltaLocalX: Float, deltaLocalY: Float) {
    if (nodeIndices.isEmpty()) return
    updateSingleElementLive(elementId) { el ->
      val pathEl = el as? VectorPathElement ?: return@updateSingleElementLive el
      val contours = CompoundPathEditorHelper.getEditableContours(pathEl)
      if (contours.isEmpty()) return@updateSingleElementLive el
      val dfx = deltaLocalX / pathEl.width.coerceAtLeast(1f)
      val dfy = deltaLocalY / pathEl.height.coerceAtLeast(1f)
      var offset = 0
      var changed = false
      val nextContours =
        contours.map { contour ->
          val nextNodes =
            contour.nodes.mapIndexed { li, node ->
              val gIdx = offset + li
              if (gIdx in nodeIndices) {
                changed = true
                node.copy(xFraction = node.xFraction + dfx, yFraction = node.yFraction + dfy)
              } else {
                node
              }
            }
          offset += contour.nodes.size
          contour.copy(nodes = nextNodes)
        }
      if (!changed) el
      else CompoundPathEditorHelper.applyContoursToPath(pathEl, nextContours, normalizeBounds = false)
    }
  }

  fun dragVectorHandle(elementId: String, nodeIndex: Int, isOutHandle: Boolean, artX: Float, artY: Float) {
    updateSingleElementLive(elementId) { el ->
      val pathEl = el as? VectorPathElement ?: return@updateSingleElementLive el
      val contours = CompoundPathEditorHelper.getEditableContours(pathEl)
      val loc = CompoundPathEditorHelper.locateGlobalIndex(contours, nodeIndex) ?: return@updateSingleElementLive el
      val (ci, li) = loc
      val contour = contours[ci]
      val node = contour.nodes[li]
      val w = pathEl.width.coerceAtLeast(1f)
      val h = pathEl.height.coerceAtLeast(1f)
      val anchorX = pathEl.x + node.xFraction * w
      val anchorY = pathEl.y + node.yFraction * h
      val dxFrac = (artX - anchorX) / w
      val dyFrac = (artY - anchorY) / h
      val updated = contour.nodes.toMutableList()
      updated[li] =
        if (isOutHandle) {
          if (node.isSmooth) {
            node.copy(handleOutDx = dxFrac, handleOutDy = dyFrac, handleInDx = -dxFrac, handleInDy = -dyFrac)
          } else {
            node.copy(handleOutDx = dxFrac, handleOutDy = dyFrac)
          }
        } else {
          if (node.isSmooth) {
            node.copy(handleInDx = dxFrac, handleInDy = dyFrac, handleOutDx = -dxFrac, handleOutDy = -dyFrac)
          } else {
            node.copy(handleInDx = dxFrac, handleInDy = dyFrac)
          }
        }
      val nextContours = contours.toMutableList()
      nextContours[ci] = contour.copy(nodes = updated)
      CompoundPathEditorHelper.applyContoursToPath(pathEl, nextContours, normalizeBounds = false)
    }
  }

  fun commitVectorNodeGesture(elementId: String) {
    val doc = _uiState.value.design
    val pathEl = doc?.activePage?.elements?.firstOrNull { it.id == elementId } as? VectorPathElement
    if (pathEl != null) {
      val contours = CompoundPathEditorHelper.getEditableContours(pathEl)
      if (contours.isNotEmpty()) {
        updateSingleElementLive(elementId) { el ->
          val cur = el as? VectorPathElement ?: return@updateSingleElementLive el
          val curContours = CompoundPathEditorHelper.getEditableContours(cur)
          CompoundPathEditorHelper.applyContoursToPath(cur, curContours, normalizeBounds = true)
        }
      }
    }
    commitElementGesture()
  }

  private fun tightlyNormalizedVectorPath(pathEl: VectorPathElement): VectorPathElement {
    if (pathEl.nodes.isEmpty() || !pathEl.compoundSvgPath.isNullOrBlank()) return pathEl
    val absNodes =
      pathEl.nodes.map { n ->
        n.copy(
          xFraction = pathEl.x + n.xFraction * pathEl.width,
          yFraction = pathEl.y + n.yFraction * pathEl.height,
          handleInDx = n.handleInDx * pathEl.width,
          handleInDy = n.handleInDy * pathEl.height,
          handleOutDx = n.handleOutDx * pathEl.width,
          handleOutDy = n.handleOutDy * pathEl.height,
        )
      }
    val tight = TightShapeGeometry.computeTightAnchorBounds(absNodes, pathEl.isClosed)
    val spanX = tight[2] - tight[0]
    val spanY = tight[3] - tight[1]
    val newW = spanX.coerceAtLeast(24f)
    val newH = spanY.coerceAtLeast(24f)
    val effMinX = if (spanX < 24f) (tight[0] + tight[2]) / 2f - newW / 2f else tight[0]
    val effMinY = if (spanY < 24f) (tight[1] + tight[3]) / 2f - newH / 2f else tight[1]
    val newLocalCx = effMinX + newW / 2f
    val newLocalCy = effMinY + newH / 2f
    val oldCx = pathEl.x + pathEl.width / 2f
    val oldCy = pathEl.y + pathEl.height / 2f
    val finalX: Float
    val finalY: Float
    if (abs(pathEl.rotationDeg) > 0.01f) {
      val dcx = newLocalCx - oldCx
      val dcy = newLocalCy - oldCy
      val rad = Math.toRadians(pathEl.rotationDeg.toDouble())
      val worldCx = oldCx + (dcx * cos(rad) - dcy * sin(rad)).toFloat()
      val worldCy = oldCy + (dcx * sin(rad) + dcy * cos(rad)).toFloat()
      finalX = worldCx - newW / 2f
      finalY = worldCy - newH / 2f
    } else {
      finalX = effMinX
      finalY = effMinY
    }
    val renormalized =
      absNodes.map { d ->
        d.copy(
          xFraction = (d.xFraction - effMinX) / newW,
          yFraction = (d.yFraction - effMinY) / newH,
          handleInDx = d.handleInDx / newW,
          handleInDy = d.handleInDy / newH,
          handleOutDx = d.handleOutDx / newW,
          handleOutDy = d.handleOutDy / newH,
        )
      }
    return pathEl.copy(
      x = finalX,
      y = finalY,
      width = newW,
      height = newH,
      nodes = renormalized,
    )
  }

  fun toggleSelectedVectorNodeSmooth() {
    val pathEl = _uiState.value.primarySelected as? VectorPathElement ?: return
    val idx = _uiState.value.selectedVectorNodeIndex ?: 0
    toggleVectorNodeSmoothAt(pathEl.id, idx)
  }

  fun addMidpointToSelectedVectorPath() {
    val pathEl = _uiState.value.primarySelected as? VectorPathElement ?: return
    val contours = CompoundPathEditorHelper.getEditableContours(pathEl)
    if (contours.isEmpty()) return
    val flatCount = contours.sumOf { it.nodes.size }
    if (flatCount < 2) return
    val gIdx = (_uiState.value.selectedVectorNodeIndex ?: 0).coerceIn(0, flatCount - 1)
    val (ci, li) = CompoundPathEditorHelper.locateGlobalIndex(contours, gIdx) ?: return
    val contour = contours[ci]
    if (contour.nodes.size < 2) return
    val nextLi = (li + 1) % contour.nodes.size
    val a = contour.nodes[li]
    val b = contour.nodes[nextLi]
    val midX = (a.xFraction + b.xFraction) / 2f
    val midY = (a.yFraction + b.yFraction) / 2f
    val (updatedContours, insertAt) =
      CompoundPathEditorHelper.insertNodeOnClosestSegment(
        contours = contours,
        fx = midX,
        fy = midY,
        width = pathEl.width,
        height = pathEl.height,
      ) ?: return
    val updatedPath = CompoundPathEditorHelper.applyContoursToPath(pathEl, updatedContours, normalizeBounds = true)
    updateSelectedVectorPath { if (it.id == pathEl.id) updatedPath else it }
    _uiState.update {
      it.copy(
        selectedVectorNodeIndex = insertAt,
        selectedVectorNodeIndices = setOf(insertAt),
      )
    }
  }

  fun deleteSelectedVectorNode() {
    val state = _uiState.value
    val pathEl = state.primarySelected as? VectorPathElement ?: return
    val targetIndices =
      state.selectedVectorNodeIndices.ifEmpty {
        val last = CompoundPathEditorHelper.getFlatNodes(pathEl).lastIndex
        if (last >= 0) setOf((state.selectedVectorNodeIndex ?: last).coerceIn(0, last)) else emptySet()
      }
    if (targetIndices.isEmpty()) return
    deleteVectorNodes(pathEl.id, targetIndices)
  }

  fun toggleSelectedVectorPathClosed() {
    updateSelectedVectorPath {
      val nextClosed = !it.isClosed
      tightlyNormalizedVectorPath(
        it.copy(
          isClosed = nextClosed,
          fillColorHex = if (nextClosed) it.fillColorHex ?: "#B4B4B4" else null,
        )
      )
    }
  }

  fun exitDirectNodeEditing() {
    _uiState.update {
      it.copy(
        isDirectNodeEditing = false,
        selectedVectorNodeIndex = null,
        selectedVectorNodeIndices = emptySet(),
        activeToolMode = StudioToolMode.SELECT,
      )
    }
  }

  fun updateSelectedVectorPath(transform: (VectorPathElement) -> VectorPathElement) {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids && el is VectorPathElement && !el.isLocked) transform(el) else el
            }
        )
      }
    }
  }

  fun updateSelectedGradient(
    startHex: String?,
    endHex: String?,
    angleDeg: Float?,
    stopsHex: List<String> = emptyList(),
    isRadial: Boolean = false,
  ) {
    val normalizedStopsHex =
      if (stopsHex.size >= 2) stopsHex
      else if (startHex != null && endHex != null) listOf(startHex, endHex)
      else emptyList()
    val effectiveStart = normalizedStopsHex.firstOrNull() ?: startHex
    val effectiveEnd = normalizedStopsHex.lastOrNull() ?: endHex
    val gst =
      if (effectiveEnd != null && normalizedStopsHex.size >= 2) {
        normalizedStopsHex.mapIndexed { idx, hex ->
          com.example.model.GradientStop(
            offset = idx.toFloat() / (normalizedStopsHex.size - 1).toFloat(),
            colorHex = com.example.model.GradientHelper.normalizeHex(hex),
          )
        }
      } else emptyList()
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    commitMutation { doc ->
      doc.updateActivePage { page ->
        page.copy(
          elements = page.elements.map { el ->
            if (el.id !in ids || el.isLocked) el
            else {
              val ang = angleDeg ?: when (el) {
                is ShapeElement -> el.gradientAngleDeg
                is VectorPathElement -> el.gradientAngleDeg
                is TextElement -> el.gradientAngleDeg
                is VectorIconElement -> el.gradientAngleDeg
                is DrawStrokeElement -> el.gradientAngleDeg
                else -> 45f
              }
              val vec =
                if (effectiveEnd == null) emptyList()
                else com.example.model.GradientHelper.resolveVector(emptyList(), ang)
              val gType = if (isRadial) "radial" else "linear"
              when (el) {
                is ShapeElement ->
                  el.copy(
                    fillColorHex = effectiveStart ?: el.fillColorHex,
                    gradientHexEnd = effectiveEnd,
                    gradientStopsHex = if (effectiveEnd == null) emptyList() else normalizedStopsHex,
                    gradientStops = gst,
                    gradientVector = vec,
                    gradientType = gType,
                    gradientAngleDeg = ang,
                    isRadialGradient = isRadial,
                  )
                is VectorPathElement ->
                  el.copy(
                    isClosed = true,
                    fillColorHex = effectiveStart ?: el.fillColorHex ?: "#4F46E5",
                    gradientHexEnd = effectiveEnd,
                    gradientStopsHex = if (effectiveEnd == null) emptyList() else normalizedStopsHex,
                    gradientStops = gst,
                    gradientVector = vec,
                    gradientType = gType,
                    gradientAngleDeg = ang,
                    isRadialGradient = isRadial,
                  )
                is TextElement ->
                  el.copy(
                    colorHex = effectiveStart ?: el.colorHex,
                    gradientHexEnd = effectiveEnd,
                    gradientStopsHex = if (effectiveEnd == null) emptyList() else normalizedStopsHex,
                    gradientStops = gst,
                    gradientVector = vec,
                    gradientType = gType,
                    gradientAngleDeg = ang,
                    isRadialGradient = isRadial,
                  )
                is VectorIconElement ->
                  el.copy(
                    fillColorHex = effectiveStart ?: el.fillColorHex,
                    gradientHexEnd = effectiveEnd,
                    gradientStopsHex = if (effectiveEnd == null) emptyList() else normalizedStopsHex,
                    gradientStops = gst,
                    gradientVector = vec,
                    gradientType = gType,
                    gradientAngleDeg = ang,
                    isRadialGradient = isRadial,
                  )
                is DrawStrokeElement ->
                  el.copy(
                    colorHex = effectiveStart ?: el.colorHex,
                    customBrushTintWithColor = if (!el.customBrushStampPath.isNullOrBlank()) true else el.customBrushTintWithColor,
                    gradientHexEnd = effectiveEnd,
                    gradientStopsHex = if (effectiveEnd == null) emptyList() else normalizedStopsHex,
                    gradientStops = gst,
                    gradientVector = vec,
                    gradientType = gType,
                    gradientAngleDeg = ang,
                    isRadialGradient = isRadial,
                  )
                else -> el
              }
            }
          }
        )
      }
    }
  }

  // ---- Illustrator-style Multi-Stop Gradient Tool Actions ----

  fun selectGradientStop(index: Int) {
    val sel = _uiState.value.primarySelected ?: return
    val isFree = com.example.model.GradientHelper.isFreeType(effectiveGradientTypeFor(sel))
    val maxIdx = if (isFree) effectiveGradientPointsFor(sel).lastIndex else effectiveGradientStopsFor(sel).lastIndex
    val clamped = if (maxIdx < 0) 0 else index.coerceIn(0, maxIdx)
    _uiState.update { it.copy(selectedGradientStopIndex = clamped) }
  }

  fun startGradientStopColorPicker() {
    val state = _uiState.value
    val sel = state.primarySelected ?: return
    _uiState.update {
      if (it.activeToolMode == StudioToolMode.EYEDROPPER && it.eyedropperGradientTargetStopIndex != null) {
        it.copy(
          activeToolMode = StudioToolMode.GRADIENT_TOOL,
          eyedropperTargetIds = emptySet(),
          eyedropperAppliesToStroke = false,
          eyedropperGradientTargetStopIndex = null,
          messageBanner = "Color picker off",
        )
      } else {
        it.copy(
          activeToolMode = StudioToolMode.EYEDROPPER,
          eyedropperTargetIds = setOf(sel.id),
          eyedropperAppliesToStroke = false,
          eyedropperGradientTargetStopIndex = state.selectedGradientStopIndex,
          activeContextSheet = null,
          messageBanner = "Tap any color on the canvas to pick it for this gradient stop",
        )
      }
    }
  }

  fun exitGradientTool() {
    _uiState.update {
      it.copy(
        activeToolMode = StudioToolMode.SELECT,
        shapeEditSubTool = StudioToolMode.SELECT,
        eyedropperGradientTargetStopIndex = null,
        activeContextSheet = null,
      )
    }
  }

  fun ensureGradientInitializedOnSelected() {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val existing = existingGradientStopsFor(sel)
    val gType = effectiveGradientTypeFor(sel)
    if (existing != null || com.example.model.GradientHelper.isFreeType(gType)) {
      val vec = effectiveGradientVectorFor(sel)
      val stops = existing ?: effectiveGradientStopsFor(sel)
      val pts = effectiveGradientPointsFor(sel)
      val needsBackfill =
        when (sel) {
          is ShapeElement -> sel.gradientStops.size < 2 || sel.gradientVector.size < 4 || (com.example.model.GradientHelper.isFreeType(sel.gradientType) && sel.gradientPoints.isEmpty())
          is VectorPathElement -> sel.gradientStops.size < 2 || sel.gradientVector.size < 4 || (com.example.model.GradientHelper.isFreeType(sel.gradientType) && sel.gradientPoints.isEmpty())
          is TextElement -> sel.gradientStops.size < 2 || sel.gradientVector.size < 4 || (com.example.model.GradientHelper.isFreeType(sel.gradientType) && sel.gradientPoints.isEmpty())
          is VectorIconElement -> sel.gradientStops.size < 2 || sel.gradientVector.size < 4 || (com.example.model.GradientHelper.isFreeType(sel.gradientType) && sel.gradientPoints.isEmpty())
          is DrawStrokeElement -> sel.gradientStops.size < 2 || sel.gradientVector.size < 4 || (com.example.model.GradientHelper.isFreeType(sel.gradientType) && sel.gradientPoints.isEmpty())
          else -> false
        }
      if (needsBackfill) {
        updateSingleElementLive(sel.id) { el ->
          applyGradientFieldsToElement(el, stops, vec, gType, pts)
        }
      }
      return
    }
    val baseHex =
      when (sel) {
        is ShapeElement ->
          if (sel.fillColorHex.equals("#00000000", true) ||
            sel.fillColorHex.equals("#B4B4B4", true) ||
            sel.fillColorHex.equals("#CBD5E1", true)
          ) "#4F46E5" else sel.fillColorHex
        is VectorPathElement -> sel.fillColorHex?.takeUnless { it.equals("#00000000", true) } ?: "#4F46E5"
        is TextElement -> sel.colorHex.takeUnless { it.equals("#00000000", true) } ?: "#4F46E5"
        is VectorIconElement -> if (sel.fillColorHex.equals("#0F172A", true)) "#4F46E5" else sel.fillColorHex
        is DrawStrokeElement -> sel.colorHex.takeUnless { it.equals("#00000000", true) } ?: "#4F46E5"
        else -> return
      }
    val initStart = com.example.model.GradientHelper.normalizeHex(baseHex, "#4F46E5")
    val initEnd = "#FB7185"
    val initStops =
      listOf(
        com.example.model.GradientStop(0f, initStart),
        com.example.model.GradientStop(1f, initEnd),
      )
    val initVec = com.example.model.GradientHelper.DEFAULT_VECTOR
    commitMutation { doc ->
      doc.updateActivePage { page ->
        page.copy(
          elements = page.elements.map { el ->
            if (el.id == sel.id && !el.isLocked) {
              applyGradientFieldsToElement(el, initStops, initVec, "linear", emptyList())
            } else el
          }
        )
      }
    }
  }

  fun updateElementGradientLive(
    elementId: String,
    stops: List<com.example.model.GradientStop>,
    vector: List<Float>,
    gradientType: String,
    points: List<com.example.model.GradientPoint>? = null,
  ) {
    val sorted = com.example.model.GradientHelper.sortAndClampStops(stops)
    val vec = if (vector.size >= 4) vector.take(4) else com.example.model.GradientHelper.DEFAULT_VECTOR
    updateSingleElementLive(elementId) { el ->
      val effPts = points ?: effectiveGradientPointsFor(el)
      applyGradientFieldsToElement(el, if (sorted.size >= 2) sorted else effectiveGradientStopsFor(el), vec, gradientType, effPts)
    }
  }

  fun commitSelectedGradient(
    stops: List<com.example.model.GradientStop>,
    vector: List<Float>,
    gradientType: String,
    points: List<com.example.model.GradientPoint>? = null,
  ) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val sorted = com.example.model.GradientHelper.sortAndClampStops(stops)
    if (sorted.size < 2 && !com.example.model.GradientHelper.isFreeType(gradientType)) return
    val vec = if (vector.size >= 4) vector.take(4) else com.example.model.GradientHelper.DEFAULT_VECTOR
    val effPts = points ?: effectiveGradientPointsFor(sel)
    val effStops = if (sorted.size >= 2) sorted else effectiveGradientStopsFor(sel)
    commitMutation { doc ->
      doc.updateActivePage { page ->
        page.copy(
          elements = page.elements.map { el ->
            if (el.id == sel.id && !el.isLocked) {
              applyGradientFieldsToElement(el, effStops, vec, gradientType, effPts)
            } else el
          }
        )
      }
    }
  }

  fun addGradientStopAt(offset: Float) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val baseStops = effectiveGradientStopsFor(sel)
    val clampedOffset = offset.coerceIn(0f, 1f)
    val newColor = com.example.model.GradientHelper.colorAtOffset(baseStops, clampedOffset)
    val newAlpha = com.example.model.GradientHelper.alphaAtOffset(baseStops, clampedOffset)
    val newStop = com.example.model.GradientStop(offset = clampedOffset, colorHex = newColor, alpha = newAlpha)
    val updated = com.example.model.GradientHelper.sortAndClampStops(baseStops + newStop)
    val newIndex = updated.indexOfFirst { it == newStop }.takeIf { it >= 0 } ?: updated.lastIndex
    val vec = effectiveGradientVectorFor(sel)
    val gType = effectiveGradientTypeFor(sel)
    commitSelectedGradient(updated, vec, gType)
    _uiState.update { it.copy(selectedGradientStopIndex = newIndex) }
  }

  fun deleteGradientStopAt(index: Int) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val baseStops = effectiveGradientStopsFor(sel)
    if (baseStops.size <= 2 || index !in baseStops.indices) return
    val updated = baseStops.toMutableList().apply { removeAt(index) }
    val vec = effectiveGradientVectorFor(sel)
    val gType = effectiveGradientTypeFor(sel)
    commitSelectedGradient(updated, vec, gType)
    _uiState.update {
      it.copy(selectedGradientStopIndex = it.selectedGradientStopIndex.coerceIn(0, updated.lastIndex))
    }
  }

  fun updateGradientStopColor(index: Int, rawHex: String, commit: Boolean = true) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val baseStops = effectiveGradientStopsFor(sel)
    if (index !in baseStops.indices) return
    val hex = com.example.model.GradientHelper.normalizeHex(rawHex, baseStops[index].colorHex)
    val updated = baseStops.toMutableList().apply { this[index] = this[index].copy(colorHex = hex) }
    val vec = effectiveGradientVectorFor(sel)
    val gType = effectiveGradientTypeFor(sel)
    if (commit) commitSelectedGradient(updated, vec, gType)
    else updateElementGradientLive(sel.id, updated, vec, gType)
  }

  fun updateGradientStopAlpha(index: Int, alpha: Float, commit: Boolean = false) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val baseStops = effectiveGradientStopsFor(sel)
    if (index !in baseStops.indices) return
    val updated = baseStops.toMutableList().apply { this[index] = this[index].copy(alpha = alpha.coerceIn(0f, 100f)) }
    val vec = effectiveGradientVectorFor(sel)
    val gType = effectiveGradientTypeFor(sel)
    if (commit) commitSelectedGradient(updated, vec, gType)
    else updateElementGradientLive(sel.id, updated, vec, gType)
  }

  fun updateAllGradientStopsAlpha(alpha: Float, commit: Boolean = false) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val clamped = alpha.coerceIn(0f, 100f)
    val baseStops = effectiveGradientStopsFor(sel)
    val updated = baseStops.map { it.copy(alpha = clamped) }
    val vec = effectiveGradientVectorFor(sel)
    val gType = effectiveGradientTypeFor(sel)
    if (commit) commitSelectedGradient(updated, vec, gType)
    else updateElementGradientLive(sel.id, updated, vec, gType)
  }

  fun updateGradientStopMidpoint(index: Int, midpoint: Float, commit: Boolean = false) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val baseStops = effectiveGradientStopsFor(sel)
    if (index !in 0 until baseStops.lastIndex) return
    val updated = baseStops.toMutableList().apply { this[index] = this[index].copy(midpoint = midpoint.coerceIn(0.1f, 0.9f)) }
    val vec = effectiveGradientVectorFor(sel)
    val gType = effectiveGradientTypeFor(sel)
    if (commit) commitSelectedGradient(updated, vec, gType)
    else updateElementGradientLive(sel.id, updated, vec, gType)
  }

  fun updateGradientStopOffset(index: Int, offset: Float, commit: Boolean = true) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val baseStops = effectiveGradientStopsFor(sel)
    if (index !in baseStops.indices) return
    val targetStop = baseStops[index].copy(offset = offset.coerceIn(0f, 1f))
    val tagged =
      baseStops.mapIndexed { i, st ->
        if (i == index) targetStop to true else st to false
      }.sortedBy { it.first.offset }
    val updated = tagged.map { it.first }
    val newIdx = tagged.indexOfFirst { it.second }.coerceIn(0, updated.lastIndex)
    val vec = effectiveGradientVectorFor(sel)
    val gType = effectiveGradientTypeFor(sel)
    if (commit) commitSelectedGradient(updated, vec, gType)
    else updateElementGradientLive(sel.id, updated, vec, gType)
    _uiState.update { it.copy(selectedGradientStopIndex = newIdx) }
  }

  fun reverseSelectedGradient() {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val gType = effectiveGradientTypeFor(sel)
    if (com.example.model.GradientHelper.isFreeType(gType)) {
      val pts = effectiveGradientPointsFor(sel).reversed()
      commitSelectedGradient(effectiveGradientStopsFor(sel), effectiveGradientVectorFor(sel), gType, pts)
      return
    }
    val reversed = com.example.model.GradientHelper.reverseStops(effectiveGradientStopsFor(sel))
    commitSelectedGradient(reversed, effectiveGradientVectorFor(sel), gType)
  }

  fun setGradientType(isRadial: Boolean) {
    setGradientTypeV2(if (isRadial) "radial" else "linear")
  }

  fun setGradientTypeV2(targetType: String) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val oldType = effectiveGradientTypeFor(sel)
    val nextType =
      when {
        targetType.equals("free", true) -> "free"
        targetType.equals("radial", true) -> "radial"
        else -> "linear"
      }
    val stops = effectiveGradientStopsFor(sel)
    val nextVec =
      when {
        nextType == "radial" && oldType != "radial" -> com.example.model.GradientHelper.DEFAULT_RADIAL_VECTOR
        nextType == "linear" && oldType != "linear" -> com.example.model.GradientHelper.DEFAULT_VECTOR
        else -> effectiveGradientVectorFor(sel)
      }
    val nextPts =
      if (nextType == "free") effectiveGradientPointsFor(sel)
      else existingGradientPointsFor(sel).orEmpty()
    commitSelectedGradient(stops, nextVec, nextType, nextPts)
    _uiState.update { it.copy(selectedGradientStopIndex = 0) }
  }

  fun setGradientAngle(angleDeg: Float, commit: Boolean) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val stops = effectiveGradientStopsFor(sel)
    val curVec = effectiveGradientVectorFor(sel)
    val newVec = com.example.model.GradientHelper.rotateVectorToAngle(curVec, angleDeg, sel.width, sel.height)
    val gType = effectiveGradientTypeFor(sel)
    if (commit) {
      updateElementGradientLive(sel.id, stops, newVec, gType)
      commitElementGesture()
    } else {
      updateElementGradientLive(sel.id, stops, newVec, gType)
    }
  }

  fun addFreeformPointAt(fx: Float, fy: Float) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val pts = effectiveGradientPointsFor(sel)
    val cx = fx.coerceIn(0f, 1f)
    val cy = fy.coerceIn(0f, 1f)
    val color = com.example.model.GradientHelper.nearestPointColor(pts, cx, cy)
    val updated = pts + com.example.model.GradientPoint(x = cx, y = cy, colorHex = color, alpha = 100f, radius = 0.7f)
    commitSelectedGradient(effectiveGradientStopsFor(sel), effectiveGradientVectorFor(sel), "free", updated)
    _uiState.update { it.copy(selectedGradientStopIndex = updated.lastIndex) }
  }

  fun deleteFreeformPointAt(index: Int) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val pts = effectiveGradientPointsFor(sel)
    if (pts.size <= 2 || index !in pts.indices) return
    val updated = pts.toMutableList().apply { removeAt(index) }
    commitSelectedGradient(effectiveGradientStopsFor(sel), effectiveGradientVectorFor(sel), "free", updated)
    _uiState.update { it.copy(selectedGradientStopIndex = it.selectedGradientStopIndex.coerceIn(0, updated.lastIndex)) }
  }

  fun updateFreeformPointColor(index: Int, rawHex: String, commit: Boolean = true) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val pts = effectiveGradientPointsFor(sel)
    if (index !in pts.indices) return
    val hex = com.example.model.GradientHelper.normalizeHex(rawHex, pts[index].colorHex)
    val updated = pts.toMutableList().apply { this[index] = this[index].copy(colorHex = hex) }
    if (commit) commitSelectedGradient(effectiveGradientStopsFor(sel), effectiveGradientVectorFor(sel), "free", updated)
    else updateElementGradientLive(sel.id, effectiveGradientStopsFor(sel), effectiveGradientVectorFor(sel), "free", updated)
  }

  fun updateFreeformPointAlpha(index: Int, alpha: Float, commit: Boolean = false) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val pts = effectiveGradientPointsFor(sel)
    if (index !in pts.indices) return
    val updated = pts.toMutableList().apply { this[index] = this[index].copy(alpha = alpha.coerceIn(0f, 100f)) }
    if (commit) commitSelectedGradient(effectiveGradientStopsFor(sel), effectiveGradientVectorFor(sel), "free", updated)
    else updateElementGradientLive(sel.id, effectiveGradientStopsFor(sel), effectiveGradientVectorFor(sel), "free", updated)
  }

  fun applyGradientPreset(startHex: String, endHex: String) {
    applyGradientPresetV2(
      com.example.model.GradientHelper.GradientPresetV2("linear", listOf(startHex, endHex))
    )
  }

  fun applyGradientPresetV2(preset: com.example.model.GradientHelper.GradientPresetV2) {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val nextType = preset.type
    val nextVec =
      if (nextType == "radial") com.example.model.GradientHelper.DEFAULT_RADIAL_VECTOR
      else com.example.model.GradientHelper.DEFAULT_VECTOR
    val nextStops =
      if (!preset.colors.isNullOrEmpty() && preset.colors.size >= 2) {
        preset.colors.mapIndexed { idx, hex ->
          com.example.model.GradientStop(
            offset = idx.toFloat() / (preset.colors.size - 1).toFloat(),
            colorHex = com.example.model.GradientHelper.normalizeHex(hex),
          )
        }
      } else effectiveGradientStopsFor(sel)
    val nextPts =
      if (nextType == "free") com.example.model.GradientHelper.DEFAULT_POINTS
      else existingGradientPointsFor(sel).orEmpty()
    commitSelectedGradient(nextStops, nextVec, nextType, nextPts)
    _uiState.update { it.copy(selectedGradientStopIndex = 0) }
  }

  fun clearSelectedGradient() {
    val sel = _uiState.value.primarySelected ?: return
    if (sel.isLocked) return
    val firstHex =
      existingGradientStopsFor(sel)?.firstOrNull()?.colorHex
        ?: existingGradientPointsFor(sel)?.firstOrNull()?.colorHex
        ?: elementPrimaryHex(sel)
        ?: "#4F46E5"
    commitMutation { doc ->
      doc.updateActivePage { page ->
        page.copy(
          elements = page.elements.map { el ->
            if (el.id == sel.id && !el.isLocked) applyColorToElement(el, firstHex) else el
          }
        )
      }
    }
    _uiState.update { it.copy(selectedGradientStopIndex = 0) }
  }

  private fun existingGradientStopsFor(el: CanvasElement): List<com.example.model.GradientStop>? =
    when (el) {
      is ShapeElement -> com.example.model.GradientHelper.resolveStops(el.fillColorHex, el.gradientHexEnd, el.gradientStopsHex, el.gradientStops)
      is VectorPathElement -> com.example.model.GradientHelper.resolveStops(el.fillColorHex, el.gradientHexEnd, el.gradientStopsHex, el.gradientStops)
      is TextElement -> com.example.model.GradientHelper.resolveStops(el.colorHex, el.gradientHexEnd, el.gradientStopsHex, el.gradientStops)
      is VectorIconElement -> com.example.model.GradientHelper.resolveStops(el.fillColorHex, el.gradientHexEnd, el.gradientStopsHex, el.gradientStops)
      is DrawStrokeElement -> com.example.model.GradientHelper.resolveStops(el.colorHex, el.gradientHexEnd, el.gradientStopsHex, el.gradientStops)
      else -> null
    }

  private fun existingGradientPointsFor(el: CanvasElement): List<com.example.model.GradientPoint>? =
    when (el) {
      is ShapeElement -> el.gradientPoints.takeIf { it.isNotEmpty() }
      is VectorPathElement -> el.gradientPoints.takeIf { it.isNotEmpty() }
      is TextElement -> el.gradientPoints.takeIf { it.isNotEmpty() }
      is VectorIconElement -> el.gradientPoints.takeIf { it.isNotEmpty() }
      is DrawStrokeElement -> el.gradientPoints.takeIf { it.isNotEmpty() }
      else -> null
    }

  private fun effectiveGradientStopsFor(el: CanvasElement): List<com.example.model.GradientStop> =
    existingGradientStopsFor(el)
      ?: listOf(
        com.example.model.GradientStop(0f, com.example.model.GradientHelper.normalizeHex(elementPrimaryHex(el), "#4F46E5")),
        com.example.model.GradientStop(1f, "#FB7185"),
      )

  private fun effectiveGradientPointsFor(el: CanvasElement): List<com.example.model.GradientPoint> =
    com.example.model.GradientHelper.resolvePoints(existingGradientPointsFor(el).orEmpty())

  private fun effectiveGradientVectorFor(el: CanvasElement): List<Float> =
    when (el) {
      is ShapeElement -> com.example.model.GradientHelper.resolveVector(el.gradientVector, el.gradientAngleDeg)
      is VectorPathElement -> com.example.model.GradientHelper.resolveVector(el.gradientVector, el.gradientAngleDeg)
      is TextElement -> com.example.model.GradientHelper.resolveVector(el.gradientVector, el.gradientAngleDeg)
      is VectorIconElement -> com.example.model.GradientHelper.resolveVector(el.gradientVector, el.gradientAngleDeg)
      is DrawStrokeElement -> com.example.model.GradientHelper.resolveVector(el.gradientVector, el.gradientAngleDeg)
      else -> com.example.model.GradientHelper.DEFAULT_VECTOR
    }

  private fun effectiveGradientTypeFor(el: CanvasElement): String =
    when (el) {
      is ShapeElement -> com.example.model.GradientHelper.normalizeType(el.gradientType, el.isRadialGradient)
      is VectorPathElement -> com.example.model.GradientHelper.normalizeType(el.gradientType, el.isRadialGradient)
      is TextElement -> com.example.model.GradientHelper.normalizeType(el.gradientType, el.isRadialGradient)
      is VectorIconElement -> com.example.model.GradientHelper.normalizeType(el.gradientType, el.isRadialGradient)
      is DrawStrokeElement -> com.example.model.GradientHelper.normalizeType(el.gradientType, el.isRadialGradient)
      else -> "linear"
    }

  private fun applyGradientFieldsToElement(
    el: CanvasElement,
    stops: List<com.example.model.GradientStop>,
    vector: List<Float>,
    gradientType: String,
    points: List<com.example.model.GradientPoint>,
  ): CanvasElement {
    val sorted = com.example.model.GradientHelper.sortAndClampStops(stops)
    val vec = if (vector.size >= 4) vector.take(4) else com.example.model.GradientHelper.DEFAULT_VECTOR
    val isFree = com.example.model.GradientHelper.isFreeType(gradientType)
    val isRadial = !isFree && gradientType.equals("radial", ignoreCase = true)
    val normalizedType = if (isFree) "free" else if (isRadial) "radial" else "linear"
    val resolvedPts = if (isFree) com.example.model.GradientHelper.resolvePoints(points) else points
    val startHex = if (isFree && resolvedPts.isNotEmpty()) resolvedPts.first().colorHex else sorted.first().colorHex
    val endHex = if (isFree && resolvedPts.isNotEmpty()) resolvedPts.last().colorHex else sorted.last().colorHex
    val legacyHexList = if (isFree && resolvedPts.isNotEmpty()) resolvedPts.map { it.colorHex } else sorted.map { it.colorHex }
    val angle = com.example.model.GradientHelper.angleFromVector(vec, el.width, el.height)
    return when (el) {
      is ShapeElement ->
        el.copy(
          fillColorHex = startHex,
          gradientHexEnd = endHex,
          gradientStopsHex = legacyHexList,
          gradientStops = sorted,
          gradientVector = vec,
          gradientType = normalizedType,
          gradientPoints = resolvedPts,
          gradientAngleDeg = angle,
          isRadialGradient = isRadial,
        )
      is VectorPathElement ->
        el.copy(
          isClosed = true,
          fillColorHex = startHex,
          gradientHexEnd = endHex,
          gradientStopsHex = legacyHexList,
          gradientStops = sorted,
          gradientVector = vec,
          gradientType = normalizedType,
          gradientPoints = resolvedPts,
          gradientAngleDeg = angle,
          isRadialGradient = isRadial,
        )
      is TextElement ->
        el.copy(
          colorHex = startHex,
          gradientHexEnd = endHex,
          gradientStopsHex = legacyHexList,
          gradientStops = sorted,
          gradientVector = vec,
          gradientType = normalizedType,
          gradientPoints = resolvedPts,
          gradientAngleDeg = angle,
          isRadialGradient = isRadial,
        )
      is VectorIconElement ->
        el.copy(
          fillColorHex = startHex,
          gradientHexEnd = endHex,
          gradientStopsHex = legacyHexList,
          gradientStops = sorted,
          gradientVector = vec,
          gradientType = normalizedType,
          gradientPoints = resolvedPts,
          gradientAngleDeg = angle,
          isRadialGradient = isRadial,
        )
      is DrawStrokeElement ->
        el.copy(
          colorHex = startHex,
          customBrushTintWithColor = if (!el.customBrushStampPath.isNullOrBlank()) true else el.customBrushTintWithColor,
          gradientHexEnd = endHex,
          gradientStopsHex = legacyHexList,
          gradientStops = sorted,
          gradientVector = vec,
          gradientType = normalizedType,
          gradientPoints = resolvedPts,
          gradientAngleDeg = angle,
          isRadialGradient = isRadial,
        )
      else -> el
    }
  }

  fun updateSelectedVectorIcon(transform: (VectorIconElement) -> VectorIconElement) {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids && el is VectorIconElement && !el.isLocked) transform(el) else el
            }
        )
      }
    }
  }

  fun beginInlineTextEdit(elementId: String) {
    val doc = _uiState.value.design ?: return
    if (doc.activePage.elements.none { it.id == elementId && it is TextElement && !it.isLocked }) return
    if (inlineTextSnapshotBeforeEdit == null) {
      inlineTextSnapshotBeforeEdit = doc
    }
  }

  fun updateTextContentLive(elementId: String, newText: String) {
    val doc = _uiState.value.design ?: return
    val currentEl = doc.activePage.elements.firstOrNull { it.id == elementId } as? TextElement ?: return
    if (currentEl.isLocked || currentEl.text == newText) return
    if (inlineTextSnapshotBeforeEdit == null) {
      inlineTextSnapshotBeforeEdit = doc
    }
    val ctx = appContext
    val updatedDoc =
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id == elementId && el is TextElement && !el.isLocked) {
                val remappedSpans =
                  com.example.model.TextSizeSpanHelper.remapAfterTextEdit(
                    spans = el.fontSizeSpans,
                    oldText = el.text,
                    newText = newText,
                    baseFontSizeSp = el.fontSizeSp,
                  )
                val remappedStyleSpans =
                  com.example.model.TextSizeSpanHelper.remapStyleSpansAfterTextEdit(
                    spans = el.styleSpans,
                    oldText = el.text,
                    newText = newText,
                  )
                val raw = el.copy(text = newText, fontSizeSpans = remappedSpans, styleSpans = remappedStyleSpans)
                if (!raw.isTextBox && ctx != null && TextMetricsHelper.metricsAffectingChanged(el, raw)) {
                  TextMetricsHelper.fitPointText(ctx, raw)
                } else {
                  raw
                }
              } else el
            }
        )
      }
    _uiState.update { it.copy(design = updatedDoc) }
  }

  fun setActiveTextSelection(elementId: String?, start: Int, end: Int) {
    val next =
      if (elementId != null && start != end) ActiveTextSelection(elementId, minOf(start, end), maxOf(start, end))
      else null
    if (_uiState.value.activeTextSelection != next) {
      _uiState.update { it.copy(activeTextSelection = next) }
    }
  }

  fun clearActiveTextSelection() {
    if (_uiState.value.activeTextSelection != null) {
      _uiState.update { it.copy(activeTextSelection = null) }
    }
  }

  /**
   * Resizes the selected character/line range when [EditorUiState.activeTextSelection] is
   * non-collapsed on the target [TextElement]; otherwise resizes the entire text element.
   */
  fun setSelectedTextFontSize(targetSizeSp: Float, deltaSp: Float? = null) {
    val state = _uiState.value
    val ids = state.selectedIds
    if (ids.isEmpty()) return
    val sel = state.activeTextSelection
    commitInlineTextEdit()
    val ctx = appContext
    commitMutation { doc ->
      val maxFont = TextMetricsHelper.maxFontSizeForArtboard(doc.widthPx, doc.heightPx)
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids && el is TextElement && !el.isLocked) {
                val useRange = sel != null && sel.elementId == el.id && !sel.isCollapsed && el.text.isNotEmpty()
                val updated =
                  if (useRange && sel != null) {
                    val curRangeSize =
                      com.example.model.TextSizeSpanHelper.effectiveSizeForSelection(el, sel.min, sel.max)
                    val nextSize =
                      (if (deltaSp != null) curRangeSize + deltaSp else targetSizeSp)
                        .coerceIn(TextMetricsHelper.MIN_FONT_SIZE_SP, maxFont)
                    val nextSpans =
                      com.example.model.TextSizeSpanHelper.applySizeToRange(
                        existing = el.fontSizeSpans,
                        textLength = el.text.length,
                        baseFontSizeSp = el.fontSizeSp,
                        rawStart = sel.min,
                        rawEnd = sel.max,
                        newSizeSp = nextSize,
                      )
                    el.copy(fontSizeSpans = nextSpans)
                  } else {
                    val nextSize =
                      (if (deltaSp != null) el.fontSizeSp + deltaSp else targetSizeSp)
                        .coerceIn(TextMetricsHelper.MIN_FONT_SIZE_SP, maxFont)
                    el.copy(fontSizeSp = nextSize, fontSizeSpans = emptyList())
                  }
                if (!updated.isTextBox && ctx != null && TextMetricsHelper.metricsAffectingChanged(el, updated)) {
                  TextMetricsHelper.fitPointText(ctx, updated)
                } else {
                  updated
                }
              } else el
            }
        )
      }
    }
  }

  /**
   * Applies bold / italic / underline / strikethrough to ONLY the selected range when
   * [EditorUiState.activeTextSelection] is non-collapsed; otherwise toggles the entire element.
   */
  fun toggleSelectedTextFormatSpan(
    toggleBold: Boolean = false,
    toggleItalic: Boolean = false,
    toggleUnderline: Boolean = false,
    toggleStrikethrough: Boolean = false,
  ) {
    val state = _uiState.value
    val ids = state.selectedIds
    if (ids.isEmpty()) return
    val sel = state.activeTextSelection
    commitInlineTextEdit()
    val ctx = appContext
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids && el is TextElement && !el.isLocked) {
                val useRange = sel != null && sel.elementId == el.id && !sel.isCollapsed && el.text.isNotEmpty()
                val updated =
                  if (useRange && sel != null) {
                    val nextBold =
                      if (toggleBold) !com.example.model.TextSizeSpanHelper.effectiveBoldForSelection(el, sel.min, sel.max) else null
                    val nextItalic =
                      if (toggleItalic) !com.example.model.TextSizeSpanHelper.effectiveItalicForSelection(el, sel.min, sel.max) else null
                    val nextUnderline =
                      if (toggleUnderline) !com.example.model.TextSizeSpanHelper.effectiveUnderlineForSelection(el, sel.min, sel.max) else null
                    val nextStrike =
                      if (toggleStrikethrough) !com.example.model.TextSizeSpanHelper.effectiveStrikethroughForSelection(el, sel.min, sel.max) else null
                    val nextSpans =
                      com.example.model.TextSizeSpanHelper.applyStyleToRange(
                        element = el,
                        rawStart = sel.min,
                        rawEnd = sel.max,
                        fontFamilyKey = null,
                        isBold = nextBold,
                        isItalic = nextItalic,
                        isUnderline = nextUnderline,
                        isStrikethrough = nextStrike,
                        colorHex = null,
                      )
                    el.copy(styleSpans = nextSpans)
                  } else {
                    val clearedSpans =
                      if (el.styleSpans.isEmpty()) emptyList()
                      else
                        el.styleSpans.mapNotNull { sp ->
                          val ns =
                            sp.copy(
                              isBold = if (toggleBold) null else sp.isBold,
                              isItalic = if (toggleItalic) null else sp.isItalic,
                              isUnderline = if (toggleUnderline) null else sp.isUnderline,
                              isStrikethrough = if (toggleStrikethrough) null else sp.isStrikethrough,
                            )
                          ns
                        }
                    val rawEl =
                      el.copy(
                        isBold = if (toggleBold) !el.isBold else el.isBold,
                        isItalic = if (toggleItalic) !el.isItalic else el.isItalic,
                        isUnderline = if (toggleUnderline) !el.isUnderline else el.isUnderline,
                        isStrikethrough = if (toggleStrikethrough) !el.isStrikethrough else el.isStrikethrough,
                      )
                    rawEl.copy(
                      styleSpans =
                        com.example.model.TextSizeSpanHelper.normalizeStyleSpans(clearedSpans, rawEl.text.length, rawEl),
                    )
                  }
                if (!updated.isTextBox && ctx != null && TextMetricsHelper.metricsAffectingChanged(el, updated)) {
                  TextMetricsHelper.fitPointText(ctx, updated)
                } else {
                  updated
                }
              } else el
            }
        )
      }
    }
  }

  /**
   * Applies [fontFamilyKey] to ONLY the selected range when non-collapsed; otherwise updates the
   * entire [TextElement]'s font family.
   */
  fun setSelectedTextFontFamily(fontFamilyKey: String) {
    val state = _uiState.value
    val ids = state.selectedIds
    if (ids.isEmpty()) return
    val sel = state.activeTextSelection
    commitInlineTextEdit()
    val ctx = appContext
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids && el is TextElement && !el.isLocked) {
                val useRange = sel != null && sel.elementId == el.id && !sel.isCollapsed && el.text.isNotEmpty()
                val updated =
                  if (useRange && sel != null) {
                    val nextSpans =
                      com.example.model.TextSizeSpanHelper.applyStyleToRange(
                        element = el,
                        rawStart = sel.min,
                        rawEnd = sel.max,
                        fontFamilyKey = fontFamilyKey,
                      )
                    el.copy(styleSpans = nextSpans)
                  } else {
                    val clearedSpans = el.styleSpans.map { it.copy(fontFamilyKey = null) }
                    val rawEl = el.copy(fontFamilyKey = fontFamilyKey)
                    rawEl.copy(
                      styleSpans =
                        com.example.model.TextSizeSpanHelper.normalizeStyleSpans(clearedSpans, rawEl.text.length, rawEl),
                    )
                  }
                if (!updated.isTextBox && ctx != null && TextMetricsHelper.metricsAffectingChanged(el, updated)) {
                  TextMetricsHelper.fitPointText(ctx, updated)
                } else {
                  updated
                }
              } else el
            }
        )
      }
    }
  }

  /**
   * Applies solid [hex] color to ONLY the selected range when non-collapsed; otherwise updates the
   * entire [TextElement]'s color (clearing gradient).
   */
  fun setSelectedTextColorHex(hex: String) {
    val state = _uiState.value
    val ids = state.selectedIds
    if (ids.isEmpty()) return
    val sel = state.activeTextSelection
    commitInlineTextEdit()
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids && el is TextElement && !el.isLocked) {
                val useRange = sel != null && sel.elementId == el.id && !sel.isCollapsed && el.text.isNotEmpty()
                if (useRange && sel != null) {
                  val nextSpans =
                    com.example.model.TextSizeSpanHelper.applyStyleToRange(
                      element = el,
                      rawStart = sel.min,
                      rawEnd = sel.max,
                      colorHex = hex,
                    )
                  el.copy(styleSpans = nextSpans)
                } else {
                  val clearedSpans = el.styleSpans.map { it.copy(colorHex = null) }
                  val rawEl =
                    el.copy(
                      colorHex = hex,
                      gradientHexEnd = null,
                      gradientStopsHex = emptyList(),
                      gradientStops = emptyList(),
                      gradientVector = emptyList(),
                      gradientType = "linear",
                      gradientPoints = emptyList(),
                      isRadialGradient = false,
                    )
                  rawEl.copy(
                    styleSpans =
                      com.example.model.TextSizeSpanHelper.normalizeStyleSpans(clearedSpans, rawEl.text.length, rawEl),
                  )
                }
              } else el
            }
        )
      }
    }
  }

  fun commitInlineTextEdit() {
    val before = inlineTextSnapshotBeforeEdit
    inlineTextSnapshotBeforeEdit = null
    val current = _uiState.value.design
    if (before != null && current != null && before != current) {
      pushUndoSnapshot(before)
      scheduleAutosave(current)
    }
  }

  fun updateSelectedText(transform: (TextElement) -> TextElement) {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    commitInlineTextEdit()
    val ctx = appContext
    commitMutation { doc ->
      val maxFont = TextMetricsHelper.maxFontSizeForArtboard(doc.widthPx, doc.heightPx)
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids && el is TextElement && !el.isLocked) {
                val raw = transform(el)
                val clamped =
                  if (raw.fontSizeSp < TextMetricsHelper.MIN_FONT_SIZE_SP || raw.fontSizeSp > maxFont) {
                    raw.copy(fontSizeSp = raw.fontSizeSp.coerceIn(TextMetricsHelper.MIN_FONT_SIZE_SP, maxFont))
                  } else raw
                if (!clamped.isTextBox && ctx != null && TextMetricsHelper.metricsAffectingChanged(el, clamped)) {
                  TextMetricsHelper.fitPointText(ctx, clamped)
                } else {
                  clamped
                }
              } else el
            }
        )
      }
    }
  }

  fun updateSelectedShape(transform: (ShapeElement) -> ShapeElement) {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids && el is ShapeElement && !el.isLocked) transform(el) else el
            }
        )
      }
    }
  }

  fun updateSelectedImage(transform: (ImageElement) -> ImageElement) {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids && el is ImageElement && !el.isLocked) transform(el) else el
            }
        )
      }
    }
  }

  fun removeBackgroundFromSelected(context: Context) {
    val primary = _uiState.value.primarySelected ?: return
    if (_uiState.value.isRemovingBackground) return
    if (primary.isLocked) {
      _uiState.update { it.copy(messageBanner = "Unlock the element first to remove background") }
      return
    }

    val targetId = primary.id
    val sourcePath =
      when (primary) {
        is ImageElement -> primary.originalFilePath ?: primary.localFilePath
        is ShapeElement ->
          if (primary.isFrame && !primary.frameImagePath.isNullOrBlank()) {
            primary.frameOriginalImagePath ?: primary.frameImagePath
          } else null
        else -> null
      }

    if (sourcePath.isNullOrBlank()) {
      _uiState.update { it.copy(messageBanner = "Select an image to remove its background") }
      return
    }

    viewModelScope.launch {
      _uiState.update { it.copy(isRemovingBackground = true, messageBanner = null) }
      BackgroundRemovalEngine.removeBackground(context, sourcePath)
        .onSuccess { result ->
          commitMutation { doc ->
            doc.updateActivePage { p ->
              p.copy(
                elements =
                  p.elements.map { el ->
                    when {
                      el.id == targetId && el is ImageElement ->
                        el.copy(
                          localFilePath = result.cutoutFilePath,
                          originalFilePath = el.originalFilePath ?: el.localFilePath,
                        )
                      el.id == targetId && el is ShapeElement && el.isFrame ->
                        el.copy(
                          frameImagePath = result.cutoutFilePath,
                          frameOriginalImagePath = el.frameOriginalImagePath ?: el.frameImagePath,
                        )
                      else -> el
                    }
                  }
              )
            }
          }
          _uiState.update {
            it.copy(
              isRemovingBackground = false,
              messageBanner = "Background removed (${result.methodUsed})",
            )
          }
        }
        .onFailure { err ->
          _uiState.update {
            it.copy(
              isRemovingBackground = false,
              messageBanner = err.localizedMessage ?: "Failed to remove background",
            )
          }
        }
    }
  }

  fun restoreOriginalBackground() {
    val primary = _uiState.value.primarySelected ?: return
    when (primary) {
      is ImageElement -> {
        val orig = primary.originalFilePath ?: return
        updateSelectedImage {
          it.copy(
            localFilePath = orig,
            originalFilePath = null,
            unenhancedFilePath = null,
            enhancedScale = 1,
          )
        }
        _uiState.update { it.copy(messageBanner = "Restored original image") }
      }
      is ShapeElement -> {
        val orig = primary.frameOriginalImagePath ?: return
        updateSelectedShape {
          it.copy(
            frameImagePath = orig,
            frameOriginalImagePath = null,
            frameUnenhancedImagePath = null,
            frameEnhancedScale = 1,
          )
        }
        _uiState.update { it.copy(messageBanner = "Restored original frame photo") }
      }
      else -> Unit
    }
  }

  fun enhanceSelectedImage(
    context: Context,
    scaleFactor: Int,
    preset: EnhancePreset = EnhancePreset.BALANCED,
  ) {
    val primary = _uiState.value.primarySelected ?: return
    if (_uiState.value.isEnhancingImage) return
    if (primary.isLocked) {
      _uiState.update { it.copy(messageBanner = "Unlock the element first to enhance image") }
      return
    }

    val clampedScale = scaleFactor.coerceIn(1, 4)
    val targetId = primary.id
    val sourcePath =
      when (primary) {
        is ImageElement -> primary.unenhancedFilePath ?: primary.localFilePath
        is ShapeElement ->
          if (primary.isFrame && !primary.frameImagePath.isNullOrBlank()) {
            primary.frameUnenhancedImagePath ?: primary.frameImagePath
          } else null
        else -> null
      }

    if (sourcePath.isNullOrBlank()) {
      _uiState.update { it.copy(messageBanner = "Select an image to enhance") }
      return
    }

    viewModelScope.launch {
      _uiState.update { it.copy(isEnhancingImage = true, messageBanner = null) }
      ImageEnhancerEngine.enhanceImage(context, sourcePath, clampedScale, preset)
        .onSuccess { res ->
          commitMutation { doc ->
            doc.updateActivePage { p ->
              p.copy(
                elements =
                  p.elements.map { el ->
                    when {
                      el.id == targetId && el is ImageElement ->
                        el.copy(
                          localFilePath = res.enhancedFilePath,
                          unenhancedFilePath = el.unenhancedFilePath ?: el.localFilePath,
                          enhancedScale = res.appliedScale,
                        )
                      el.id == targetId && el is ShapeElement && el.isFrame ->
                        el.copy(
                          frameImagePath = res.enhancedFilePath,
                          frameUnenhancedImagePath = el.frameUnenhancedImagePath ?: el.frameImagePath,
                          frameEnhancedScale = res.appliedScale,
                        )
                      else -> el
                    }
                  }
              )
            }
          }
          _uiState.update {
            it.copy(
              isEnhancingImage = false,
              messageBanner =
                "Enhanced ${res.appliedScale}× (${res.inputWidth}×${res.inputHeight} → ${res.outputWidth}×${res.outputHeight})",
            )
          }
        }
        .onFailure { err ->
          _uiState.update {
            it.copy(
              isEnhancingImage = false,
              messageBanner = err.localizedMessage ?: "Failed to enhance image",
            )
          }
        }
    }
  }

  fun restorePreEnhanceImage() {
    val primary = _uiState.value.primarySelected ?: return
    when (primary) {
      is ImageElement -> {
        val prev = primary.unenhancedFilePath ?: return
        updateSelectedImage {
          it.copy(localFilePath = prev, unenhancedFilePath = null, enhancedScale = 1)
        }
        _uiState.update { it.copy(messageBanner = "Reverted image enhancement") }
      }
      is ShapeElement -> {
        val prev = primary.frameUnenhancedImagePath ?: return
        updateSelectedShape {
          it.copy(frameImagePath = prev, frameUnenhancedImagePath = null, frameEnhancedScale = 1)
        }
        _uiState.update { it.copy(messageBanner = "Reverted frame enhancement") }
      }
      else -> Unit
    }
  }

  fun aiEditSelectedImage(
    context: Context,
    instruction: String,
    preset: AdCreativePreset? = AdCreativePreset.PRODUCT_HERO,
  ) {
    val primary = _uiState.value.primarySelected ?: return
    if (_uiState.value.isAiImageBusy) return
    if (primary.isLocked) {
      _uiState.update { it.copy(messageBanner = "Unlock the element first to AI-edit image") }
      return
    }
    val targetId = primary.id
    val sourcePath =
      when (primary) {
        is ImageElement -> primary.localFilePath
        is ShapeElement ->
          if (primary.isFrame && !primary.frameImagePath.isNullOrBlank()) {
            primary.frameImagePath
          } else null
        else -> null
      }
    if (sourcePath.isNullOrBlank()) {
      _uiState.update { it.copy(messageBanner = "Select an image to edit with AI") }
      return
    }

    viewModelScope.launch {
      _uiState.update {
        it.copy(
          isAiImageBusy = true,
          aiImageStatusMessage = "Preparing AI image edit (Free Fast AI)…",
          aiImageError = null,
          messageBanner = null,
        )
      }
      NanoBananaImageStudio.editImage(
        context = context,
        sourceImagePath = sourcePath,
        instruction = instruction,
        preset = preset,
        engine = com.example.ai.ImageStudioEngine.FREE_FAST_CLOUD,
        onStatusUpdate = { status ->
          _uiState.update { it.copy(aiImageStatusMessage = status) }
        },
      )
        .onSuccess { res ->
          loadAiStudioImagesDirectory(context)
          commitMutation { doc ->
            doc.updateActivePage { p ->
              p.copy(
                elements =
                  p.elements.map { el ->
                    when {
                      el.id == targetId && el is ImageElement ->
                        el.copy(
                          localFilePath = res.filePath,
                          preAiEditFilePath = el.preAiEditFilePath ?: el.localFilePath,
                        )
                      el.id == targetId && el is ShapeElement && el.isFrame ->
                        el.copy(
                          frameImagePath = res.filePath,
                          framePreAiEditImagePath = el.framePreAiEditImagePath ?: el.frameImagePath,
                        )
                      else -> el
                    }
                  }
              )
            }
          }
          _uiState.update {
            it.copy(
              isAiImageBusy = false,
              aiImageStatusMessage = null,
              aiImageError = null,
              messageBanner = "Applied AI Edit (${res.width}×${res.height})",
            )
          }
        }
        .onFailure { err ->
          val msg = err.localizedMessage ?: "AI image editing failed."
          _uiState.update {
            it.copy(
              isAiImageBusy = false,
              aiImageStatusMessage = null,
              aiImageError = msg,
              messageBanner = msg,
            )
          }
        }
    }
  }

  fun restorePreAiEditImage() {
    val primary = _uiState.value.primarySelected ?: return
    when (primary) {
      is ImageElement -> {
        val prev = primary.preAiEditFilePath ?: return
        updateSelectedImage {
          it.copy(localFilePath = prev, preAiEditFilePath = null)
        }
        _uiState.update { it.copy(messageBanner = "Restored photo before AI Edit") }
      }
      is ShapeElement -> {
        val prev = primary.framePreAiEditImagePath ?: return
        updateSelectedShape {
          it.copy(frameImagePath = prev, framePreAiEditImagePath = null)
        }
        _uiState.update { it.copy(messageBanner = "Restored frame photo before AI Edit") }
      }
      else -> Unit
    }
  }

  fun updateSelectedDraw(transform: (DrawStrokeElement) -> DrawStrokeElement) {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids && el is DrawStrokeElement && !el.isLocked) transform(el) else el
            }
        )
      }
    }
  }

  fun updateSelectedTable(transform: (TableElement) -> TableElement) {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids && el is TableElement && !el.isLocked) transform(el) else el
            }
        )
      }
    }
  }

  fun updateSelectedMetadata(
    comment: String? = null,
    linkUrl: String? = null,
    altText: String? = null,
    animationKind: ElementAnimation? = null,
    animationDurationMs: Int? = null,
  ) {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids) {
                el.withMetadata(
                  comment = comment ?: el.comment,
                  linkUrl = linkUrl ?: el.linkUrl,
                  altText = altText ?: el.altText,
                  animationKind = animationKind ?: el.animationKind,
                  animationDurationMs = animationDurationMs ?: el.animationDurationMs,
                )
              } else el
            }
        )
      }
    }
  }

  fun convertSelectedShapeToFrame() {
    val selectedShapes = _uiState.value.selectedElements.filterIsInstance<ShapeElement>().filter { !it.isLocked }
    if (selectedShapes.isEmpty()) return
    val targetFrame = selectedShapes.any { !it.isFrame }
    updateSelectedShape { shape ->
      shape.copy(isFrame = targetFrame)
    }
    _uiState.update {
      it.copy(messageBanner = if (targetFrame) "Changed to frame" else "Reverted from frame")
    }
  }

  fun createComponentFromSelected() {
    val sel = _uiState.value.selectedElements
    if (sel.isEmpty()) return
    val compGroupId = newId()
    val clonedIds = mutableSetOf<String>()
    commitMutation { doc ->
      doc.updateActivePage { p ->
        val copies =
          sel.map { el ->
            el.duplicateWithOffset(48f).withGroupId(compGroupId).also { clonedIds.add(it.id) }
          }
        p.copy(elements = p.elements + copies)
      }
    }
    if (clonedIds.isNotEmpty()) {
      _uiState.update {
        it.copy(
          selectedIds = clonedIds,
          messageBanner = "Created reusable component group",
        )
      }
    }
  }

  fun updateSelectedOpacity(opacity: Float) {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids && !el.isLocked) el.withOpacity(opacity) else el
            }
        )
      }
    }
  }

  fun updateSelectedBlendMode(blendMode: ElementBlendMode) {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids && !el.isLocked) el.withBlendMode(blendMode) else el
            }
        )
      }
    }
  }

  fun updateElementPosition(
    elementId: String,
    x: Float,
    y: Float,
    width: Float,
    height: Float,
    rotationDeg: Float,
    opacity: Float,
  ) {
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id == elementId && !el.isLocked) {
                el.withBounds(x = x, y = y, width = width, height = height, rotationDeg = rotationDeg)
                  .withOpacity(opacity)
              } else {
                el
              }
            }
        )
      }
    }
  }

  fun nudgeSelected(dx: Float, dy: Float) {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids && !el.isLocked) el.withBounds(x = el.x + dx, y = el.y + dy) else el
            }
        )
      }
    }
  }

  fun alignSelected(action: AlignmentAction) {
    val doc = _uiState.value.design ?: return
    val rawIds = _uiState.value.selectedIds
    if (rawIds.isEmpty()) return
    commitMutation { d ->
      d.updateActivePage { p ->
        val selectedGroupIds =
          p.elements
            .filter { it.id in rawIds && !it.groupId.isNullOrBlank() }
            .mapNotNull { it.groupId }
            .toSet()

        // Expand selection to include all unlocked members of any selected group so a group
        // always aligns rigidly as one single merged unit without scrambling inner layers.
        val effectiveElements =
          p.elements.filter { el ->
            !el.isLocked && (el.id in rawIds || (!el.groupId.isNullOrBlank() && el.groupId in selectedGroupIds))
          }
        if (effectiveElements.isEmpty()) return@updateActivePage p

        val units: Map<String, List<CanvasElement>> =
          effectiveElements.groupBy { el ->
            val gid = el.groupId
            if (!gid.isNullOrBlank()) "G:$gid" else "E:${el.id}"
          }

        val deltasByElementId = mutableMapOf<String, Pair<Float, Float>>()
        val artW = doc.widthPx.toFloat()
        val artH = doc.heightPx.toFloat()

        // Multi-selection aligns to the FIRST / leader selected object (or group) in place.
        // Single-object (or single-group) selection aligns flush to the artboard edges/corners.
        val alignToLeader = units.size > 1
        val refBounds =
          if (alignToLeader) {
            val effectiveById = effectiveElements.associateBy { it.id }
            val leaderEl = rawIds.firstNotNullOfOrNull { effectiveById[it] } ?: effectiveElements.first()
            val leaderUnitKey =
              if (!leaderEl.groupId.isNullOrBlank()) "G:${leaderEl.groupId}" else "E:${leaderEl.id}"
            val leaderMembers = units[leaderUnitKey] ?: listOf(leaderEl)
            com.example.model.unionWorldBounds(leaderMembers)
          } else {
            com.example.model.WorldBounds(left = 0f, top = 0f, right = artW, bottom = artH)
          } ?: return@updateActivePage p

        units.values.forEach { members ->
          val uBounds = com.example.model.unionWorldBounds(members) ?: return@forEach
          val dx =
            when (action) {
              AlignmentAction.LEFT -> refBounds.left - uBounds.left
              AlignmentAction.CENTER_H -> refBounds.centerX - uBounds.centerX
              AlignmentAction.RIGHT -> refBounds.right - uBounds.right
              AlignmentAction.TOP,
              AlignmentAction.MIDDLE_V,
              AlignmentAction.BOTTOM -> 0f
            }
          val dy =
            when (action) {
              AlignmentAction.TOP -> refBounds.top - uBounds.top
              AlignmentAction.MIDDLE_V -> refBounds.centerY - uBounds.centerY
              AlignmentAction.BOTTOM -> refBounds.bottom - uBounds.bottom
              AlignmentAction.LEFT,
              AlignmentAction.CENTER_H,
              AlignmentAction.RIGHT -> 0f
            }
          members.forEach { el -> deltasByElementId[el.id] = dx to dy }
        }

        p.copy(
          elements =
            p.elements.map { el ->
              val dxy = deltasByElementId[el.id]
              if (dxy == null) el
              else el.withBounds(x = el.x + dxy.first, y = el.y + dxy.second)
            }
        )
      }
    }
  }

  fun flipSelectedInPlace(horizontal: Boolean, vertical: Boolean) {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids && !el.isLocked) {
                val nextFlipX = if (horizontal) !el.flipX else el.flipX
                val nextFlipY = if (vertical) !el.flipY else el.flipY
                val singleAxisFlip = horizontal xor vertical
                val nextRot =
                  if (singleAxisFlip && el.rotationDeg != 0f) {
                    ((-el.rotationDeg % 360f) + 360f) % 360f
                  } else {
                    el.rotationDeg
                  }
                el.withBounds(rotationDeg = nextRot).withFlip(flipX = nextFlipX, flipY = nextFlipY)
              } else el
            }
        )
      }
    }
  }

  fun reflectSelected(
    direction: ReflectDirection,
    opacityMultiplier: Float = 0.65f,
    gapPx: Float = 8f,
  ) {
    val sel = _uiState.value.selectedElements.filter { !it.isLocked }
    if (sel.isEmpty()) return
    val unionMinX = sel.minOf { it.x }
    val unionMinY = sel.minOf { it.y }
    val unionMaxX = sel.maxOf { it.x + it.width }
    val unionMaxY = sel.maxOf { it.y + it.height }
    val newIds = mutableSetOf<String>()

    commitMutation { doc ->
      doc.updateActivePage { p ->
        val reflected =
          sel.map { el ->
            val copy = el.duplicateWithOffset(0f)
            newIds.add(copy.id)
            val nextX =
              when (direction) {
                ReflectDirection.LEFT -> 2f * unionMinX - gapPx - el.x - el.width
                ReflectDirection.RIGHT -> 2f * unionMaxX + gapPx - el.x - el.width
                ReflectDirection.UP, ReflectDirection.DOWN -> el.x
              }
            val nextY =
              when (direction) {
                ReflectDirection.UP -> 2f * unionMinY - gapPx - el.y - el.height
                ReflectDirection.DOWN -> 2f * unionMaxY + gapPx - el.y - el.height
                ReflectDirection.LEFT, ReflectDirection.RIGHT -> el.y
              }
            val nextFlipX =
              if (direction == ReflectDirection.LEFT || direction == ReflectDirection.RIGHT) !el.flipX
              else el.flipX
            val nextFlipY =
              if (direction == ReflectDirection.UP || direction == ReflectDirection.DOWN) !el.flipY
              else el.flipY
            val nextRot =
              if (el.rotationDeg != 0f) ((-el.rotationDeg % 360f) + 360f) % 360f else 0f
            copy
              .withBounds(x = nextX, y = nextY, rotationDeg = nextRot)
              .withFlip(flipX = nextFlipX, flipY = nextFlipY)
              .withOpacity((el.opacity * opacityMultiplier).coerceIn(0.05f, 1f))
          }
        p.copy(elements = p.elements + reflected)
      }
    }

    if (newIds.isNotEmpty()) {
      _uiState.update {
        it.copy(
          selectedIds = newIds,
          messageBanner = "Reflected ${direction.label}",
        )
      }
    }
  }

  fun applyPathfinder(op: PathfinderOp) {
    val doc = _uiState.value.design ?: return
    val sel = _uiState.value.selectedElements.filter {
      !it.isLocked && VectorPathfinderEngine.supportsElement(it)
    }
    if (sel.size < 2) {
      _uiState.update {
        it.copy(messageBanner = "Select 2 or more shapes or vector paths for Pathfinder")
      }
      return
    }
    val combined = VectorPathfinderEngine.combine(sel, op)
    if (combined == null) {
      _uiState.update {
        it.copy(messageBanner = "Selected shapes do not intersect for ${op.label}")
      }
      return
    }

    val selIds = sel.map { it.id }.toSet()
    val firstIdx = doc.activePage.elements.indexOfFirst { it.id in selIds }.coerceAtLeast(0)
    commitMutation { d ->
      d.updateActivePage { p ->
        val remaining = p.elements.filterNot { it.id in selIds }.toMutableList()
        val insertAt = firstIdx.coerceIn(0, remaining.size)
        remaining.add(insertAt, combined)
        p.copy(elements = remaining)
      }
    }
    _uiState.update {
      it.copy(
        selectedIds = setOf(combined.id),
        activeContextSheet = null,
        isDirectNodeEditing = false,
        selectedVectorNodeIndex = null,
        selectedVectorNodeIndices = emptySet(),
        messageBanner = "Applied Pathfinder: ${op.label}",
      )
    }
  }

  fun copySelected() {
    val state = _uiState.value
    val doc = state.design ?: return
    val selectedIds = state.selectedIds
    // Keep exact stacking (layer) order when copying so pasted designs render identically.
    val ordered = doc.activePage.elements.filter { it.id in selectedIds }
    if (ordered.isEmpty()) return
    DesignClipboardStore.copy(
      elements = ordered,
      sourceDesignId = doc.id,
      sourceWidthPx = doc.widthPx,
      sourceHeightPx = doc.heightPx,
      context = appContext,
    )
    _uiState.update { it.copy(canPaste = true, messageBanner = "Copied ${ordered.size} item(s)") }
  }

  fun pasteClipboard() {
    val doc = _uiState.value.design ?: return
    val ctx = appContext
    // 1. If the user copied a newer image from a website/browser/gallery, paste that image directly.
    if (ctx != null && DesignClipboardStore.shouldPreferSystemImageClipboard(ctx)) {
      pasteImageFromSystemClipboard(ctx)
      return
    }

    // 2. Otherwise paste copied in-app elements (works across files/projects!) at exact original size.
    val payload = DesignClipboardStore.peek()
    if (payload == null || payload.elements.isEmpty()) {
      if (ctx != null && DesignClipboardStore.hasSystemClipboardImageCandidate(ctx)) {
        pasteImageFromSystemClipboard(ctx)
      } else {
        _uiState.update { it.copy(messageBanner = "Nothing to paste yet") }
      }
      return
    }

    val isSameDoc = payload.sourceDesignId == doc.id
    val groupMap = mutableMapOf<String, String>()
    val sourceEls = payload.elements
    val uMinX = sourceEls.minOf { it.x }
    val uMinY = sourceEls.minOf { it.y }
    val uMaxX = sourceEls.maxOf { it.x + it.width }
    val uMaxY = sourceEls.maxOf { it.y + it.height }
    val unionW = (uMaxX - uMinX).coerceAtLeast(1f)
    val unionH = (uMaxY - uMinY).coerceAtLeast(1f)

    val (dx, dy) =
      if (isSameDoc) {
        42f to 42f
      } else {
        // Different project/artboard: preserve exact original dimensions (never scale!)
        // and exact original position if inside the new artboard, otherwise center cleanly.
        val fitsAtOriginal =
          uMinX >= 0f && uMinY >= 0f && uMaxX <= doc.widthPx.toFloat() && uMaxY <= doc.heightPx.toFloat()
        if (fitsAtOriginal) {
          0f to 0f
        } else {
          ((doc.widthPx.toFloat() - unionW) * 0.5f - uMinX) to
            ((doc.heightPx.toFloat() - unionH) * 0.5f - uMinY)
        }
      }

    val newIds = mutableSetOf<String>()
    commitMutation { d ->
      d.updateActivePage { p ->
        val copies =
          sourceEls.map { src ->
            val remappedGroup = src.groupId?.let { gid -> groupMap.getOrPut(gid) { newId() } }
            val copy =
              src.duplicateWithOffset(0f)
                .withBounds(x = src.x + dx, y = src.y + dy)
                .withGroupId(remappedGroup)
            newIds.add(copy.id)
            copy
          }
        p.copy(elements = p.elements + copies)
      }
    }
    if (newIds.isNotEmpty()) {
      _uiState.update {
        it.copy(
          selectedIds = newIds,
          multiSelectMode = newIds.size > 1 && groupMap.size != 1,
          messageBanner = "Pasted ${newIds.size} item(s)",
        )
      }
    }
  }

  private fun pasteImageFromSystemClipboard(context: Context) {
    viewModelScope.launch {
      _uiState.update { it.copy(messageBanner = "Pasting image…") }
      val result = DesignClipboardStore.importImageFromSystemClipboard(context)
      result
        .onSuccess { (file, label) ->
          val doc = _uiState.value.design ?: return@onSuccess
          val aspect =
            withContext(Dispatchers.IO) {
              val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
              BitmapFactory.decodeFile(file.absolutePath, opts)
              if (opts.outWidth > 0 && opts.outHeight > 0) {
                opts.outWidth.toFloat() / opts.outHeight.toFloat()
              } else {
                1f
              }
            }
          val maxW = (doc.widthPx * 0.80f).coerceAtLeast(120f)
          val maxH = (doc.heightPx * 0.80f).coerceAtLeast(120f)
          val prefW = (doc.widthPx * 0.55f).coerceIn(140f, maxW)
          var targetW = prefW
          var targetH = targetW / aspect
          if (targetH > maxH) {
            targetH = maxH
            targetW = targetH * aspect
          }
          val imgEl =
            ImageElement(
              id = newId(),
              name = label,
              x = (doc.widthPx - targetW) * 0.5f,
              y = (doc.heightPx - targetH) * 0.5f,
              width = targetW,
              height = targetH,
              localFilePath = file.absolutePath,
            )
          commitMutation { d -> d.updateActivePage { p -> p.copy(elements = p.elements + imgEl) } }
          _uiState.update {
            it.copy(
              selectedIds = setOf(imgEl.id),
              isToolPanelOpen = false,
              isToolsDockOpen = false,
              activeBrush = null,
              isEraserActive = false,
              canPaste = true,
              messageBanner = "Image pasted onto canvas",
            )
          }
        }
        .onFailure {
          // If system clipboard didn't contain a fetchable image, fall back to in-app clipboard.
          val fallback = DesignClipboardStore.peek()
          if (fallback != null && fallback.elements.isNotEmpty()) {
            _uiState.update { it.copy(messageBanner = "Could not load web image — try copying image directly") }
          } else {
            _uiState.update { it.copy(messageBanner = "Could not paste image from clipboard") }
          }
        }
    }
  }

  fun copySelectedStyle() {
    val primary = _uiState.value.primarySelected ?: return
    copiedStyleElement = primary
    _uiState.update { it.copy(canPasteStyle = true, messageBanner = "Style copied") }
  }

  fun pasteSelectedStyle() {
    val styleSrc = copiedStyleElement ?: return
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    commitMutation { doc ->
      doc.updateActivePage { page ->
        page.copy(
          elements =
            page.elements.map { target ->
              if (target.id !in ids || target.isLocked) target
              else when {
                target is TextElement && styleSrc is TextElement ->
                  target.copy(
                    fontFamilyKey = styleSrc.fontFamilyKey,
                    fontSizeSp = styleSrc.fontSizeSp,
                    colorHex = styleSrc.colorHex,
                    gradientHexEnd = styleSrc.gradientHexEnd,
                    gradientStopsHex = styleSrc.gradientStopsHex,
                    gradientAngleDeg = styleSrc.gradientAngleDeg,
                    isRadialGradient = styleSrc.isRadialGradient,
                    isBold = styleSrc.isBold,
                    isItalic = styleSrc.isItalic,
                    isUnderline = styleSrc.isUnderline,
                    isStrikethrough = styleSrc.isStrikethrough,
                    isUppercase = styleSrc.isUppercase,
                    textAlign = styleSrc.textAlign,
                    lineHeightMultiplier = styleSrc.lineHeightMultiplier,
                    letterSpacingEm = styleSrc.letterSpacingEm,
                    effect = styleSrc.effect,
                    backgroundColorHex = styleSrc.backgroundColorHex,
                    backgroundCornerRadiusDp = styleSrc.backgroundCornerRadiusDp,
                    strokeColorHex = styleSrc.strokeColorHex,
                    strokeWidthDp = styleSrc.strokeWidthDp,
                    verticalAnchor = styleSrc.verticalAnchor,
                    textPosition = styleSrc.textPosition,
                    curveDegrees = styleSrc.curveDegrees,
                    opacity = styleSrc.opacity,
                    blendMode = styleSrc.blendMode,
                  )
                target is ShapeElement && styleSrc is ShapeElement ->
                  target.copy(
                    fillColorHex = styleSrc.fillColorHex,
                    gradientHexEnd = styleSrc.gradientHexEnd,
                    gradientStopsHex = styleSrc.gradientStopsHex,
                    gradientAngleDeg = styleSrc.gradientAngleDeg,
                    isRadialGradient = styleSrc.isRadialGradient,
                    strokeColorHex = styleSrc.strokeColorHex,
                    strokeWidthDp = styleSrc.strokeWidthDp,
                    strokeStyle = styleSrc.strokeStyle,
                    cornerRadiusDp = styleSrc.cornerRadiusDp,
                    effect = styleSrc.effect,
                    opacity = styleSrc.opacity,
                    blendMode = styleSrc.blendMode,
                  )
                else ->
                  target.withOpacity(styleSrc.opacity).withBlendMode(styleSrc.blendMode)
              }
            }
        )
      }
    }
    _uiState.update { it.copy(messageBanner = "Style pasted") }
  }

  fun groupSelected() {
    val ids = _uiState.value.selectedIds
    if (ids.size < 2) return
    val newGroupId = newId()
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements = p.elements.map { el -> if (el.id in ids) el.withGroupId(newGroupId) else el }
        )
      }
    }
    _uiState.update { it.copy(multiSelectMode = false) }
  }

  fun ungroupSelected() {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    val nextSelectedIds = mutableSetOf<String>()
    var didChange = false
    commitMutation { doc ->
      doc.updateActivePage { p ->
        val nextElements = mutableListOf<CanvasElement>()
        p.elements.forEach { el ->
          if (el.id in ids) {
            val ungrouped = el.withGroupId(null)
            if (ungrouped is VectorPathElement && !ungrouped.isLocked && TextMetricsHelper.hasMultipleOuterContours(ungrouped.compoundSvgPath)) {
              val parts = TextMetricsHelper.splitVectorPathElementIfCompound(ungrouped)
              if (parts.size > 1) {
                didChange = true
                parts.forEach { part ->
                  nextElements.add(part)
                  nextSelectedIds.add(part.id)
                }
              } else {
                if (el.groupId != null) didChange = true
                nextElements.add(ungrouped)
                nextSelectedIds.add(ungrouped.id)
              }
            } else {
              if (el.groupId != null) didChange = true
              nextElements.add(ungrouped)
              nextSelectedIds.add(ungrouped.id)
            }
          } else {
            nextElements.add(el)
          }
        }
        p.copy(elements = nextElements)
      }
    }
    if (didChange || nextSelectedIds.isNotEmpty()) {
      _uiState.update {
        it.copy(
          selectedIds = nextSelectedIds.ifEmpty { it.selectedIds },
          multiSelectMode = nextSelectedIds.size > 1,
        )
      }
    }
  }

  fun duplicateSelected() {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    val newIds = mutableSetOf<String>()
    commitMutation { doc ->
      doc.updateActivePage { p ->
        val copies =
          p.elements
            .filter { it.id in ids }
            .map { el -> el.duplicateWithOffset(42f).also { newIds.add(it.id) } }
        p.copy(elements = p.elements + copies)
      }
    }
    if (newIds.isNotEmpty()) {
      _uiState.update { it.copy(selectedIds = newIds) }
    }
  }

  fun deleteSelected() {
    val state = _uiState.value
    if ((state.isDirectNodeEditing ||
        state.activeToolMode == StudioToolMode.DIRECT_SELECT ||
        state.activeToolMode == StudioToolMode.DELETE_ANCHOR_POINT) &&
      (state.selectedVectorNodeIndices.isNotEmpty() || state.selectedVectorNodeIndex != null) &&
      state.primarySelected is VectorPathElement
    ) {
      deleteSelectedVectorNode()
      return
    }
    val ids = state.selectedIds
    if (ids.isEmpty()) return
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(elements = p.elements.filterNot { it.id in ids && !it.isLocked })
      }
    }
    _uiState.update { it.copy(selectedIds = emptySet(), activeTextSelection = null, activeContextSheet = null) }
  }

  fun cutSelected() {
    if (_uiState.value.selectedIds.isEmpty()) return
    copySelected()
    deleteSelected()
  }

  fun selectAllElements() {
    val elements = _uiState.value.design?.activePage?.elements ?: return
    val ids = elements.filter { it.isVisible && !it.isLocked }.map { it.id }.toSet()
    if (ids.isEmpty()) return
    _uiState.update { it.copy(selectedIds = ids, multiSelectMode = ids.size > 1) }
  }

  fun toggleHideSelected() {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    commitMutation { doc ->
      doc.updateActivePage { p ->
        val anyVisible = p.elements.any { it.id in ids && it.isVisible }
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids) el.withVisibility(!anyVisible) else el
            }
        )
      }
    }
    _uiState.update { it.copy(selectedIds = emptySet(), activeContextSheet = null) }
  }

  fun toggleLockSelected() {
    val ids = _uiState.value.selectedIds
    if (ids.isEmpty()) return
    var lockedNow = false
    commitMutation { doc ->
      doc.updateActivePage { p ->
        val anyUnlocked = p.elements.any { it.id in ids && !it.isLocked }
        lockedNow = anyUnlocked
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id in ids) el.withLock(anyUnlocked) else el
            }
        )
      }
    }
    if (lockedNow) {
      _uiState.update { state ->
        state.copy(
          activeContextSheet =
            if (state.activeContextSheet == ContextSheet.LAYERS) ContextSheet.LAYERS else null,
          isDirectNodeEditing = false,
        )
      }
    }
  }

  fun toggleElementLock(elementId: String) {
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id == elementId) el.withLock(!el.isLocked) else el
            }
        )
      }
    }
  }

  fun toggleElementVisibility(elementId: String) {
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              if (el.id == elementId) el.withVisibility(!el.isVisible) else el
            }
        )
      }
    }
  }

  fun moveLayer(elementId: String, delta: Int) {
    commitMutation { doc ->
      doc.updateActivePage { p ->
        val list = p.elements.toMutableList()
        val index = list.indexOfFirst { it.id == elementId }
        if (index == -1) return@updateActivePage p
        val targetIndex = (index + delta).coerceIn(0, list.lastIndex)
        if (targetIndex == index) return@updateActivePage p
        val item = list.removeAt(index)
        list.add(targetIndex, item)
        p.copy(elements = list)
      }
    }
  }

  fun bringSelectedForward() {
    val id = _uiState.value.primarySelected?.id ?: return
    moveLayer(id, +1)
  }

  fun sendSelectedBackward() {
    val id = _uiState.value.primarySelected?.id ?: return
    moveLayer(id, -1)
  }

  fun bringSelectedToFront() {
    val id = _uiState.value.primarySelected?.id ?: return
    val size = _uiState.value.design?.activePage?.elements?.size ?: return
    moveLayer(id, size)
  }

  fun sendSelectedToBack() {
    val id = _uiState.value.primarySelected?.id ?: return
    val size = _uiState.value.design?.activePage?.elements?.size ?: return
    moveLayer(id, -size)
  }

  fun makeClippingMask(): Boolean {
    val state = _uiState.value
    val doc = state.design ?: return false
    val page = doc.activePage
    val selectedWithIndex =
      page.elements.mapIndexedNotNull { idx, el ->
        if (el.id in state.selectedIds && !el.isLocked) idx to el else null
      }
    if (selectedWithIndex.size < 2) {
      _uiState.update {
        it.copy(messageBanner = "Select objects and a top shape/path to make a clipping mask")
      }
      return false
    }

    val maskPair =
      selectedWithIndex.lastOrNull { (_, el) -> VectorPathfinderEngine.supportsElement(el) }
        ?: run {
          _uiState.update {
            it.copy(messageBanner = "Clipping mask needs a top shape, path, or vector icon")
          }
          return false
        }
    val contentPairs = selectedWithIndex.filter { it.first != maskPair.first }
    if (contentPairs.isEmpty()) {
      _uiState.update {
        it.copy(messageBanner = "Select objects beneath the mask shape to clip")
      }
      return false
    }

    val maskEl = maskPair.second
    val localPath = VectorPathfinderEngine.elementToLocalPath(maskEl) ?: return false
    val maskW = maskEl.width.coerceAtLeast(1f)
    val maskH = maskEl.height.coerceAtLeast(1f)
    val boxBounds = android.graphics.RectF(0f, 0f, maskW, maskH)
    val svgNormalized = TextMetricsHelper.androidPathToNormalizedSvg(localPath, boxBounds) ?: return false

    val maskCx = maskEl.x + maskW / 2f
    val maskCy = maskEl.y + maskH / 2f
    val rad = Math.toRadians((-maskEl.rotationDeg).toDouble())
    val cosR = cos(rad)
    val sinR = sin(rad)

    val maskStrokeColor =
      when (maskEl) {
        is ShapeElement -> if (maskEl.strokeWidthDp > 0f) maskEl.strokeColorHex else null
        is VectorPathElement -> if (maskEl.strokeWidthDp > 0f) maskEl.strokeColorHex else null
        else -> null
      }
    val maskStrokeWidth =
      when (maskEl) {
        is ShapeElement -> maskEl.strokeWidthDp
        is VectorPathElement -> maskEl.strokeWidthDp
        else -> 0f
      }

    val rebasedChildren =
      contentPairs.map { (_, child) ->
        val childCx = child.x + child.width / 2f
        val childCy = child.y + child.height / 2f
        val dxWorld = childCx - maskCx
        val dyWorld = childCy - maskCy
        val localDx = (dxWorld * cosR - dyWorld * sinR).toFloat()
        val localDy = (dxWorld * sinR + dyWorld * cosR).toFloat()
        val localChildCx = maskW / 2f + localDx
        val localChildCy = maskH / 2f + localDy
        val localX = localChildCx - child.width / 2f
        val localY = localChildCy - child.height / 2f
        val localRot = child.rotationDeg - maskEl.rotationDeg
        ClipGroupHelper.rebaseChildElement(
          child = child,
          x = localX,
          y = localY,
          rotationDeg = localRot,
          clearGroup = true,
        )
      }

    val clipGroup =
      ClipGroupElement(
        id = newId(),
        name = "Clipping Mask",
        x = maskEl.x,
        y = maskEl.y,
        width = maskW,
        height = maskH,
        rotationDeg = maskEl.rotationDeg,
        opacity = maskEl.opacity,
        blendMode = maskEl.blendMode,
        svgPathNormalized = svgNormalized,
        maskStrokeColorHex = maskStrokeColor,
        maskStrokeWidthDp = maskStrokeWidth,
        baseWidth = maskW,
        baseHeight = maskH,
        children = rebasedChildren,
      )

    val removedContentIds = contentPairs.map { it.second.id }.toSet()
    commitMutation { cur ->
      cur.updateActivePage { p ->
        val next =
          p.elements.mapNotNull { el ->
            when (el.id) {
              maskEl.id -> clipGroup
              in removedContentIds -> null
              else -> el
            }
          }
        p.copy(elements = next)
      }
    }
    _uiState.update {
      it.copy(
        selectedIds = setOf(clipGroup.id),
        multiSelectMode = false,
        messageBanner = "Clipping mask created",
      )
    }
    return true
  }

  fun releaseClippingMask(): Boolean {
    val state = _uiState.value
    val doc = state.design ?: return false
    val selectedMaskEls =
      doc.activePage.elements.filter { el ->
        el.id in state.selectedIds &&
          !el.isLocked &&
          (el is ClipGroupElement || (el is ImageElement && el.clipMask != null))
      }
    if (selectedMaskEls.isEmpty()) {
      _uiState.update { it.copy(messageBanner = "Select a clipping mask to release") }
      return false
    }

    val restoredIds = mutableSetOf<String>()
    val byId = selectedMaskEls.associateBy { it.id }

    commitMutation { cur ->
      cur.updateActivePage { p ->
        val next = mutableListOf<CanvasElement>()
        for (el in p.elements) {
          val masked = byId[el.id]
          if (masked == null) {
            next.add(el)
            continue
          }
          when (masked) {
            is ClipGroupElement -> {
              val scaledChildren = ClipGroupHelper.scaledChildren(masked)
              val rad = Math.toRadians(masked.rotationDeg.toDouble())
              val cosR = cos(rad)
              val sinR = sin(rad)
              val maskCx = masked.x + masked.width / 2f
              val maskCy = masked.y + masked.height / 2f
              scaledChildren.forEach { child ->
                val rawDx = (child.x + child.width / 2f) - masked.width / 2f
                val rawDy = (child.y + child.height / 2f) - masked.height / 2f
                val dxLocal = if (masked.flipX) -rawDx else rawDx
                val dyLocal = if (masked.flipY) -rawDy else rawDy
                val worldCx = maskCx + (dxLocal * cosR - dyLocal * sinR).toFloat()
                val worldCy = maskCy + (dxLocal * sinR + dyLocal * cosR).toFloat()
                val rebased =
                  ClipGroupHelper.rebaseChildElement(
                    child = child,
                    x = worldCx - child.width / 2f,
                    y = worldCy - child.height / 2f,
                    rotationDeg = masked.rotationDeg + child.rotationDeg,
                    clearGroup = false,
                  ).let { r ->
                    if (masked.flipX || masked.flipY) {
                      r.withFlip(r.flipX xor masked.flipX, r.flipY xor masked.flipY)
                    } else r
                  }
                next.add(rebased)
                restoredIds.add(rebased.id)
              }
              val restoredMask =
                VectorPathElement(
                  id = newId(),
                  name = "Clipping Path",
                  x = masked.x,
                  y = masked.y,
                  width = masked.width,
                  height = masked.height,
                  rotationDeg = masked.rotationDeg,
                  flipX = masked.flipX,
                  flipY = masked.flipY,
                  nodes = emptyList(),
                  isClosed = true,
                  fillColorHex = null,
                  strokeColorHex = masked.maskStrokeColorHex ?: "#6366F1",
                  strokeWidthDp = masked.maskStrokeWidthDp.takeIf { it > 0f } ?: 1.5f,
                  compoundSvgPath = masked.svgPathNormalized,
                )
              next.add(restoredMask)
              restoredIds.add(restoredMask.id)
            }
            is ImageElement -> {
              val cm = masked.clipMask ?: continue
              val dxLocal = ((cm.contentOffsetXFrac + cm.contentWidthFrac / 2f) - 0.5f) * masked.width
              val dyLocal = ((cm.contentOffsetYFrac + cm.contentHeightFrac / 2f) - 0.5f) * masked.height
              val rad = Math.toRadians(masked.rotationDeg.toDouble())
              val cosR = cos(rad)
              val sinR = sin(rad)
              val maskCx = masked.x + masked.width / 2f
              val maskCy = masked.y + masked.height / 2f
              val origImgCx = maskCx + (dxLocal * cosR - dyLocal * sinR).toFloat()
              val origImgCy = maskCy + (dxLocal * sinR + dyLocal * cosR).toFloat()
              val origW = (masked.width * cm.contentWidthFrac).coerceAtLeast(36f)
              val origH = (masked.height * cm.contentHeightFrac).coerceAtLeast(36f)

              val restoredImg =
                masked.copy(
                  name = masked.name.removeSuffix(" (Masked)"),
                  x = origImgCx - origW / 2f,
                  y = origImgCy - origH / 2f,
                  width = origW,
                  height = origH,
                  rotationDeg = masked.rotationDeg + cm.contentRotationDeg,
                  flipX = cm.contentFlipX,
                  flipY = cm.contentFlipY,
                  clipMask = null,
                )
              val restoredMask =
                VectorPathElement(
                  id = newId(),
                  name = "Clipping Path",
                  x = masked.x,
                  y = masked.y,
                  width = masked.width,
                  height = masked.height,
                  rotationDeg = masked.rotationDeg,
                  nodes = emptyList(),
                  isClosed = true,
                  fillColorHex = null,
                  strokeColorHex = cm.maskStrokeColorHex ?: "#6366F1",
                  strokeWidthDp = cm.maskStrokeWidthDp.takeIf { it > 0f } ?: 1.5f,
                  compoundSvgPath = cm.svgPathNormalized,
                )
              next.add(restoredImg)
              next.add(restoredMask)
              restoredIds.add(restoredImg.id)
              restoredIds.add(restoredMask.id)
            }
            else -> next.add(el)
          }
        }
        p.copy(elements = next)
      }
    }
    _uiState.update {
      it.copy(
        selectedIds = restoredIds,
        multiSelectMode = restoredIds.size > 1,
        messageBanner = "Clipping mask released",
      )
    }
    return true
  }

  fun undo() {
    if (_uiState.value.draftPathNodes.isNotEmpty()) {
      undoLastDraftNode()
      return
    }
    commitInlineTextEdit()
    val current = _uiState.value.design ?: return
    val previous = undoStack.removeLastOrNull() ?: return
    redoStack.addLast(current)
    _uiState.update {
      it.copy(
        design = previous,
        selectedIds =
          it.selectedIds.filter { id -> previous.activePage.elements.any { el -> el.id == id } }.toSet(),
        canUndo = undoStack.isNotEmpty() || it.draftPathNodes.isNotEmpty(),
        canRedo = redoStack.isNotEmpty() || draftNodeRedoStack.isNotEmpty(),
        versionCount = undoStack.size,
      )
    }
    scheduleAutosave(previous)
  }

  fun redo() {
    val state = _uiState.value
    if (
      (state.activeToolMode == StudioToolMode.PEN || state.activeToolMode == StudioToolMode.CURVATURE) &&
        draftNodeRedoStack.isNotEmpty()
    ) {
      val restored = draftNodeRedoStack.removeLast()
      val appended = state.draftPathNodes + restored
      val next =
        if (state.activeToolMode == StudioToolMode.CURVATURE) recomputeDraftCurvatureHandles(appended, false)
        else appended
      _uiState.update {
        it.copy(
          draftPathNodes = next,
          selectedDraftNodeIndex = next.lastIndex.takeIf { idx -> idx >= 0 },
          canUndo = undoStack.isNotEmpty() || next.isNotEmpty(),
          canRedo = redoStack.isNotEmpty() || draftNodeRedoStack.isNotEmpty(),
        )
      }
      return
    }
    commitInlineTextEdit()
    val current = _uiState.value.design ?: return
    val next = redoStack.removeLastOrNull() ?: return
    undoStack.addLast(current)
    _uiState.update {
      it.copy(
        design = next,
        selectedIds =
          it.selectedIds.filter { id -> next.activePage.elements.any { el -> el.id == id } }.toSet(),
        canUndo = undoStack.isNotEmpty() || it.draftPathNodes.isNotEmpty(),
        canRedo = redoStack.isNotEmpty() || draftNodeRedoStack.isNotEmpty(),
        versionCount = undoStack.size,
      )
    }
    scheduleAutosave(next)
  }

  fun getVersionSnapshots(): List<VersionSnapshotItem> {
    return undoStack.mapIndexed { idx, doc ->
      VersionSnapshotItem(
        index = idx,
        label = if (idx == 0) "Initial saved state" else "Edit revision #$idx",
        elementCount = doc.elementCount,
      )
    }.asReversed()
  }

  fun restoreVersionSnapshot(index: Int) {
    val docToRestore = undoStack.getOrNull(index) ?: return
    commitMutation { docToRestore.copy(updatedAtMillis = System.currentTimeMillis()) }
    _uiState.update { it.copy(messageBanner = "Restored revision #$index") }
  }

  fun saveNow() {
    val doc = _uiState.value.design ?: return
    autosaveJob?.cancel()
    viewModelScope.launch {
      _uiState.update { it.copy(isSaving = true, saveStatusLabel = "Saving…") }
      repository
        .updateDesign(doc)
        .onSuccess {
          _uiState.update {
            it.copy(
              isSaving = false,
              saveStatusLabel = "All changes saved",
              messageBanner = "All changes saved locally",
            )
          }
        }
        .onFailure {
          _uiState.update { it.copy(isSaving = false, saveStatusLabel = "Save failed") }
        }
    }
  }

  fun makeCopyAndSwitch(onSwitched: (String) -> Unit) {
    val doc = _uiState.value.design ?: return
    viewModelScope.launch {
      repository
        .duplicateDesign(doc)
        .onSuccess { newId ->
          _uiState.update { it.copy(messageBanner = "Created copy in Projects") }
          onSwitched(newId)
        }
        .onFailure { err ->
          _uiState.update { it.copy(messageBanner = err.localizedMessage ?: "Failed to duplicate") }
        }
    }
  }

  fun createNewBlankDesign(onCreated: (String) -> Unit) {
    val cur = _uiState.value.design
    createCustomBlankDesign(
      title = "Untitled design",
      presetName = cur?.presetName ?: "Instagram Post",
      widthPx = cur?.widthPx ?: 1080,
      heightPx = cur?.heightPx ?: 1080,
      backgroundColorHex = "#FFFFFF",
      onCreated = onCreated,
    )
  }

  fun createCustomBlankDesign(
    title: String,
    presetName: String,
    widthPx: Int,
    heightPx: Int,
    backgroundColorHex: String = "#FFFFFF",
    onCreated: (String) -> Unit,
  ) {
    val page =
      DesignPage(
        id = newId(),
        name = "Page 1",
        backgroundColorHex = backgroundColorHex.ifBlank { "#FFFFFF" },
      )
    val newDoc =
      DesignDocument(
        id = newId(),
        title = title.trim().ifEmpty { "Custom Artboard" },
        presetName = presetName.trim().ifEmpty { "Custom" },
        widthPx = widthPx.coerceIn(50, 8000),
        heightPx = heightPx.coerceIn(50, 8000),
        activePageId = page.id,
        pages = listOf(page),
        elementCount = 0,
      )
    viewModelScope.launch {
      repository.createDesign(newDoc).onSuccess { id -> onCreated(id) }
    }
  }

  fun toggleStarred() {
    commitMutation { doc -> doc.copy(isStarred = !doc.isStarred) }
  }

  fun toggleAvailableOffline() {
    commitMutation { doc -> doc.copy(isAvailableOffline = !doc.isAvailableOffline) }
  }

  fun moveToFolder(folder: String) {
    commitMutation { doc -> doc.copy(folderName = folder) }
    _uiState.update { it.copy(messageBanner = "Moved to $folder") }
  }

  fun updateAccessLevel(level: String) {
    commitMutation { doc -> doc.copy(accessLevel = level) }
  }

  fun addCollaborator(emailOrName: String) {
    val clean = emailOrName.trim()
    if (clean.isEmpty()) return
    commitMutation { doc ->
      if (clean in doc.collaborators) doc
      else doc.copy(collaborators = doc.collaborators + clean)
    }
  }

  fun findAndReplaceText(find: String, replace: String): Int {
    if (find.isEmpty()) return 0
    var replacedCount = 0
    commitMutation { doc ->
      doc.updateActivePage { p ->
        p.copy(
          elements =
            p.elements.map { el ->
              when {
                el is TextElement && el.text.contains(find, ignoreCase = true) -> {
                  replacedCount++
                  val updated = el.copy(text = el.text.replace(find, replace, ignoreCase = true))
                  val ctx = appContext
                  if (!updated.isTextBox && ctx != null) TextMetricsHelper.fitPointText(ctx, updated)
                  else updated
                }
                el is ShapeElement && el.labelText.contains(find, ignoreCase = true) -> {
                  replacedCount++
                  el.copy(labelText = el.labelText.replace(find, replace, ignoreCase = true))
                }
                else -> el
              }
            }
        )
      }
    }
    _uiState.update {
      it.copy(
        messageBanner =
          if (replacedCount > 0) "Replaced $replacedCount item(s)"
          else "No matching text found"
      )
    }
    return replacedCount
  }

  fun moveToTrash(onDeleted: () -> Unit) {
    val id = _uiState.value.design?.id ?: return
    viewModelScope.launch {
      repository.deleteDesign(id).onSuccess { onDeleted() }
    }
  }

  fun exportWithOptions(
    context: Context,
    format: ExportFormat,
    scaleMultiplier: Float,
    qualityOption: ExportQualityOption,
    transparentBackground: Boolean,
    saveSettings: Boolean,
    customFileName: String? = null,
    useArtboards: Boolean = false,
    exportAllArtboards: Boolean = true,
    artboardRangeSpec: String = "",
    dpi: Int = 300,
    onCompleted: ((ExportResult) -> Unit)? = null,
  ) {
    val doc = _uiState.value.design ?: return
    if (_uiState.value.isExporting) return
    val safeDpi = dpi.coerceIn(1, 300)

    val targetIndices =
      if (useArtboards) {
        if (exportAllArtboards) {
          doc.pages.indices.toList()
        } else {
          ArtboardExportEngine.parseArtboardRange(artboardRangeSpec, doc.pages.size)
        }
      } else {
        emptyList()
      }

    if (useArtboards && targetIndices.isEmpty()) {
      _uiState.update {
        it.copy(messageBanner = "Enter a valid page range (1–${doc.pages.size})")
      }
      return
    }

    exportJob?.cancel()
    val scaleLabel =
      if (scaleMultiplier == scaleMultiplier.toInt().toFloat()) "${scaleMultiplier.toInt()}x"
      else "${"%.1f".format(scaleMultiplier)}x"
    val taskLabel =
      if (useArtboards && targetIndices.size > 1) {
        "Exporting ${targetIndices.size} pages (${format.title} · $safeDpi DPI)…"
      } else {
        "Exporting ${format.title} · $scaleLabel ($safeDpi DPI)…"
      }
    exportJob =
      viewModelScope.launch {
        if (saveSettings) {
          _uiState.update {
            it.copy(
              savedExportFormat = format,
              savedExportScale = scaleMultiplier,
              savedExportQuality = qualityOption,
              savedTransparentBg = transparentBackground,
            )
          }
        }
        _uiState.update {
          it.copy(isExporting = true, activeTaskLabel = taskLabel, messageBanner = null)
        }
        try {
          if (useArtboards && format != ExportFormat.PDF) {
            ArtboardExportEngine.exportArtboards(
              context = context,
              design = doc,
              pageIndices = targetIndices,
              format = format,
              scaleMultiplier = scaleMultiplier,
              qualityOption = qualityOption,
              transparentBackground = transparentBackground,
              customFileName = customFileName,
              dpi = safeDpi,
              onProgress = { completed, total, artNum ->
                if (completed < total) {
                  _uiState.update {
                    it.copy(
                      activeTaskLabel = "Exporting ${format.title} (${completed + 1}/$total) · Page $artNum…",
                    )
                  }
                }
              },
            )
              .onSuccess { results ->
                val last = results.lastOrNull()
                val updatedDoc = doc.copy(exportCount = doc.exportCount + results.size)
                val dest =
                  if (format == ExportFormat.PNG || format == ExportFormat.JPG) "Gallery"
                  else "Downloads"
                val msg =
                  if (results.size == 1 && last != null) {
                    "Saved ${format.title} (${last.fileName}) to $dest"
                  } else {
                    "Saved ${results.size} ${format.title} files to $dest"
                  }
                _uiState.update {
                  it.copy(
                    design = updatedDoc,
                    isExporting = false,
                    activeTaskLabel = null,
                    latestExport = last,
                    messageBanner = msg,
                  )
                }
                scheduleAutosave(updatedDoc)
                if (last != null) onCompleted?.invoke(last)
              }
              .onFailure { err ->
                _uiState.update {
                  it.copy(
                    isExporting = false,
                    activeTaskLabel = null,
                    messageBanner = err.localizedMessage ?: "Export failed.",
                  )
                }
              }
          } else {
            val pagesOverride =
              if (useArtboards && format == ExportFormat.PDF) {
                targetIndices.map { doc.pages[it] }
              } else {
                null
              }
            val pdfSuffix =
              if (useArtboards && format == ExportFormat.PDF && !exportAllArtboards && targetIndices.size == 1) {
                val padWidth = maxOf(2, doc.pages.size.toString().length)
                "_${(targetIndices.first() + 1).toString().padStart(padWidth, '0')}"
              } else {
                ""
              }
            ArtboardExportEngine.exportDesign(
              context = context,
              design = doc,
              format = format,
              scaleMultiplier = scaleMultiplier,
              qualityOption = qualityOption,
              transparentBackground = transparentBackground,
              customFileName = customFileName,
              pagesOverride = pagesOverride,
              fileNameSuffix = pdfSuffix,
              dpi = safeDpi,
            )
              .onSuccess { res ->
                val updatedDoc = doc.copy(exportCount = doc.exportCount + 1)
                _uiState.update {
                  it.copy(
                    design = updatedDoc,
                    isExporting = false,
                    activeTaskLabel = null,
                    latestExport = res,
                    messageBanner = "Saved ${format.title} (${res.fileName}) to Gallery / Downloads",
                  )
                }
                scheduleAutosave(updatedDoc)
                onCompleted?.invoke(res)
              }
              .onFailure { err ->
                _uiState.update {
                  it.copy(
                    isExporting = false,
                    activeTaskLabel = null,
                    messageBanner = err.localizedMessage ?: "Export failed.",
                  )
                }
              }
          }
        } catch (_: CancellationException) {
          _uiState.update { it.copy(isExporting = false, activeTaskLabel = null) }
        }
      }
  }

  fun quickDownloadPngToGallery(context: Context) {
    val doc = _uiState.value.design
    val defaultScale = if (doc != null && maxOf(doc.widthPx, doc.heightPx) <= 1400) 2f else 1f
    exportWithOptions(
      context = context,
      format = ExportFormat.PNG,
      scaleMultiplier = defaultScale,
      qualityOption = ExportQualityOption.HIGH,
      transparentBackground = false,
      saveSettings = false,
    )
  }

  fun importVectorFileToCanvas(context: Context, uri: Uri) {
    val doc = _uiState.value.design ?: return
    importJob?.cancel()
    importJob =
      viewModelScope.launch {
        _uiState.update {
          it.copy(isImporting = true, activeTaskLabel = "Importing SVG / EPS / PDF…", messageBanner = null)
        }
        try {
          VectorFileImporter.importVectorFile(context, uri)
            .onSuccess { imported ->
              val srcPage = imported.pages.firstOrNull()
              val rawEls = srcPage?.elements.orEmpty()
              if (rawEls.isEmpty()) {
                _uiState.update {
                  it.copy(isImporting = false, activeTaskLabel = null, messageBanner = "No layers found in file.")
                }
                return@onSuccess
              }
              val scale =
                if (imported.widthPx != doc.widthPx || imported.heightPx != doc.heightPx) {
                  min(
                    doc.widthPx.toFloat() / imported.widthPx.coerceAtLeast(1),
                    doc.heightPx.toFloat() / imported.heightPx.coerceAtLeast(1),
                  ).coerceAtMost(1f)
                } else 1f
              val offsetX = (doc.widthPx - imported.widthPx * scale) / 2f
              val offsetY = (doc.heightPx - imported.heightPx * scale) / 2f
              val placed =
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                  val groupMap = mutableMapOf<String, String>()
                  rawEls.map { el ->
                    val nx = el.x * scale + offsetX
                    val ny = el.y * scale + offsetY
                    val nw = (el.width * scale).coerceAtLeast(12f)
                    val nh = (el.height * scale).coerceAtLeast(12f)
                    val freshId = newId()
                    val freshGroup = el.groupId?.let { gid -> groupMap.getOrPut(gid) { newId() } }
                    val resized = el.withBounds(nx, ny, nw, nh, el.rotationDeg)
                    when (resized) {
                      is ShapeElement -> resized.copy(id = freshId, groupId = freshGroup)
                      is TextElement ->
                        resized.copy(
                          id = freshId,
                          groupId = freshGroup,
                          fontSizeSp = (resized.fontSizeSp * scale).coerceAtLeast(8f),
                        )
                      is ImageElement -> resized.copy(id = freshId, groupId = freshGroup)
                      is DrawStrokeElement -> resized.copy(id = freshId, groupId = freshGroup)
                      is TableElement -> resized.copy(id = freshId, groupId = freshGroup)
                      is VectorPathElement -> resized.copy(id = freshId, groupId = freshGroup)
                      is VectorIconElement -> resized.copy(id = freshId, groupId = freshGroup)
                      is ClipGroupElement ->
                        resized.copy(
                          id = freshId,
                          groupId = freshGroup,
                          children = resized.children.map { ClipGroupHelper.renewIds(it) },
                        )
                    }
                  }
                }
              commitMutation { current ->
                current.updateActivePage { page ->
                  page.copy(elements = page.elements + placed)
                }
              }
              _uiState.update {
                it.copy(
                  isImporting = false,
                  activeTaskLabel = null,
                  selectedIds = placed.map { el -> el.id }.toSet(),
                  messageBanner =
                    if (imported.restoredLossless) "Restored ${placed.size} editable layers (100% lossless)"
                    else "Imported ${placed.size} layers from ${imported.title}",
                )
              }
            }
            .onFailure { err ->
              _uiState.update {
                it.copy(
                  isImporting = false,
                  activeTaskLabel = null,
                  messageBanner = err.localizedMessage ?: "Failed to import SVG / EPS / PDF file.",
                )
              }
            }
        } catch (_: CancellationException) {
          _uiState.update { it.copy(isImporting = false, activeTaskLabel = null) }
        }
      }
  }

  fun importVectorFileAsNewDesign(context: Context, uri: Uri, onCreated: (String) -> Unit) {
    importJob?.cancel()
    importJob =
      viewModelScope.launch {
        _uiState.update {
          it.copy(isImporting = true, activeTaskLabel = "Opening SVG / EPS…", messageBanner = null)
        }
        try {
          VectorFileImporter.importVectorFile(context, uri)
            .onSuccess { imported ->
              val pages = imported.pages.ifEmpty { listOf(DesignPage()) }
              val totalEls = pages.sumOf { it.elements.size }
              val newDoc =
                DesignDocument(
                  id = newId(),
                  title = imported.title,
                  presetName = "Imported Vector",
                  widthPx = imported.widthPx,
                  heightPx = imported.heightPx,
                  activePageId = pages.first().id,
                  pages = pages,
                  elementCount = totalEls,
                )
              repository.createDesign(newDoc)
                .onSuccess { createdId ->
                  _uiState.update {
                    it.copy(
                      isImporting = false,
                      activeTaskLabel = null,
                      messageBanner =
                        if (imported.restoredLossless) "Opened ${imported.title} losslessly"
                        else "Opened ${imported.title} as editable vector design",
                    )
                  }
                  onCreated(createdId)
                }
                .onFailure { err ->
                  _uiState.update {
                    it.copy(
                      isImporting = false,
                      activeTaskLabel = null,
                      messageBanner = err.localizedMessage ?: "Could not save imported design.",
                    )
                  }
                }
            }
            .onFailure { err ->
              _uiState.update {
                it.copy(
                  isImporting = false,
                  activeTaskLabel = null,
                  messageBanner = err.localizedMessage ?: "Failed to open SVG / EPS file.",
                )
              }
            }
        } catch (_: CancellationException) {
          _uiState.update { it.copy(isImporting = false, activeTaskLabel = null) }
        }
      }
  }

  fun cancelBackgroundTask() {
    val hadActive = _uiState.value.isExporting || _uiState.value.isImporting
    exportJob?.cancel()
    importJob?.cancel()
    exportJob = null
    importJob = null
    if (hadActive) {
      _uiState.update {
        it.copy(
          isExporting = false,
          isImporting = false,
          activeTaskLabel = null,
          messageBanner = "Cancelled",
        )
      }
    }
  }

  override fun onCleared() {
    autosaveJob?.cancel()
    exportJob?.cancel()
    importJob?.cancel()
    super.onCleared()
  }

  fun clearMessageBanner() {
    _uiState.update { it.copy(messageBanner = null) }
  }

  fun showMessageBanner(message: String) {
    _uiState.update { it.copy(messageBanner = message) }
  }

  fun clearLatestExport() {
    _uiState.update { it.copy(latestExport = null) }
  }

  private fun commitMutation(transform: (DesignDocument) -> DesignDocument) {
    val current = _uiState.value.design ?: return
    val updated = transform(current)
    if (updated == current) return
    pushUndoSnapshot(current)
    _uiState.update { it.copy(design = updated) }
    scheduleAutosave(updated)
  }

  private fun pushUndoSnapshot(snapshot: DesignDocument) {
    if (undoStack.size >= MAX_HISTORY) {
      undoStack.removeFirst()
    }
    undoStack.addLast(snapshot)
    redoStack.clear()
    _uiState.update {
      it.copy(
        canUndo = undoStack.isNotEmpty() || it.draftPathNodes.isNotEmpty(),
        canRedo = redoStack.isNotEmpty() || draftNodeRedoStack.isNotEmpty(),
        versionCount = undoStack.size,
      )
    }
  }

  private fun scheduleAutosave(document: DesignDocument) {
    autosaveJob?.cancel()
    _uiState.update { it.copy(isSaving = true, saveStatusLabel = "Saving…") }
    autosaveJob =
      viewModelScope.launch {
        delay(AUTOSAVE_DEBOUNCE_MS)
        repository
          .updateDesign(document)
          .onSuccess {
            _uiState.update { it.copy(isSaving = false, saveStatusLabel = "All changes saved") }
          }
          .onFailure {
            _uiState.update { it.copy(isSaving = false, saveStatusLabel = "Save failed") }
          }
      }
  }

  companion object {
    private const val MAX_HISTORY = 50
    private const val AUTOSAVE_DEBOUNCE_MS = 1000L

    fun provideFactory(
      repository: DesignRepository,
      designId: String,
    ): ViewModelProvider.Factory = viewModelFactory {
      initializer { EditorViewModel(repository, designId) }
    }
  }
}
