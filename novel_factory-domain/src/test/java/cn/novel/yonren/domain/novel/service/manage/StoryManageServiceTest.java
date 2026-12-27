package cn.novel.yonren.domain.novel.service.manage;

import cn.novel.yonren.api.dto.ChapterContentDTO;
import cn.novel.yonren.api.dto.ChapterMetaDTO;
import cn.novel.yonren.api.dto.ChapterSaveRequestDTO;
import cn.novel.yonren.api.dto.ChapterSaveResponseDTO;
import cn.novel.yonren.api.dto.DeleteStoryResponseDTO;
import cn.novel.yonren.api.dto.FactTimelineDTO;
import cn.novel.yonren.api.dto.PendingFactDTO;
import cn.novel.yonren.api.dto.StoryGenerateRequestDTO;
import cn.novel.yonren.api.dto.StoryResumeDTO;
import cn.novel.yonren.api.dto.StorySummaryDTO;
import cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository;
import cn.novel.yonren.domain.novel.model.entity.ChapterContentEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.FinaleAuditEntity;
import cn.novel.yonren.domain.novel.config.StoryProperties;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;
import cn.novel.yonren.domain.novel.service.armory.worker.ChapterWorker;
import cn.novel.yonren.domain.novel.model.valobj.BookExport;
import cn.novel.yonren.domain.novel.model.valobj.BookFormat;
import cn.novel.yonren.domain.novel.model.valobj.authoring.StoryAuthoringSnapshot;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterDecisionProfile;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterDecisionProfileSet;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterDepthSettings;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterExecutionContext;
import cn.novel.yonren.domain.novel.service.armory.authoring.StoryAuthoringService;
import cn.novel.yonren.domain.novel.service.armory.character.CharacterDecisionProfileService;
import cn.novel.yonren.domain.novel.service.armory.edit.ChapterEditService;
import cn.novel.yonren.domain.novel.service.armory.memory.StoryMemoryService;
import cn.novel.yonren.domain.novel.service.export.BookExportService;
import cn.novel.yonren.domain.novel.service.job.JobRegistry;
import cn.novel.yonren.types.exception.AppException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 故事库应用服务测试：从 trigger 的 StoryManageControllerTest 全量迁移而来
 * （分层重构——断言逐条搬运，不合并不简化）。
 * 覆盖：列表/章节列表/读章/保存 + 作业守卫/目录不存在/空正文 + 导出/续写准备/删除。
 */
class StoryManageServiceTest {

    private static final String DIR = "20260902-story-0001";
    private static final Path STORY_DIR = Paths.get("/workspace/20260902-story-0001");

    @Mock
    private IStoryRepository storyRepository;
    @Mock
    private JobRegistry jobRegistry;
    @Mock
    private ChapterEditService chapterEditService;
    @Mock
    private BookExportService bookExportService;
    @Mock
    private StoryMemoryService storyMemoryService;
    @Mock
    private ChapterWorker chapterWorker;

    @InjectMocks
    private StoryManageService service;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
    }

    @Test
    void retryFinaleValidatesDraftAndCommitsOnceWithoutAppending() throws Exception {
        var chapter = new ChapterContentEntity(1, "归途", "忽见故人。");
        var last = ChapterSummaryEntity.builder().chapterNo(1).completionState("PENDING_FINALE_AUDIT")
                .arcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(1).build())
                .manuscriptHash("已失效").build();
        var history = List.of(last);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "storyProperties", new StoryProperties());
        when(storyRepository.chapterWorkBasis(STORY_DIR)).thenReturn("version");
        when(storyRepository.readStoryMeta(STORY_DIR)).thenReturn(new IStoryRepository.StoryMeta(1, "MINI_ARC"));
        when(storyRepository.readChapterSummaries(STORY_DIR)).thenReturn(history);
        when(storyRepository.readChapterNumbers(STORY_DIR)).thenReturn(List.of(1));
        when(storyRepository.readChapter(STORY_DIR, 1)).thenReturn(chapter);
        when(storyRepository.readStoryBible(STORY_DIR)).thenReturn("归途");
        assertThrows(AppException.class, () -> service.retryFinaleLocked(STORY_DIR));
        verify(chapterWorker, never()).reviewMiniArcFinale(any(), any(), any(), any(), any());
        last.setManuscriptHash(ChapterManuscript.of(chapter).hash());
        var audit = new FinaleAuditEntity();
        audit.setOverallPass(true);
        when(chapterWorker.reviewMiniArcFinale(any(), any(), any(), any(), any())).thenReturn(audit);
        service.retryFinaleLocked(STORY_DIR);
        service.retryFinaleLocked(STORY_DIR);
        verify(chapterWorker).reviewMiniArcFinale(any(), any(), any(), eq(history), eq(List.of(chapter)));
        verify(storyRepository).commitFinale(STORY_DIR, "version", history);
        verify(storyRepository, never()).writeChapters(any(), any());
        assertEquals("STORY_COMPLETED", last.getCompletionState());
    }

    @Test
    void listStories_returnsAllWithActiveJobFlag() throws Exception {
        when(storyRepository.listStories()).thenReturn(List.of(
                new IStoryRepository.StorySummary(DIR, "测试小说", 5, 1000L)));
        when(jobRegistry.isActiveForStory(DIR)).thenReturn(true);

        List<StorySummaryDTO> result = service.listStories();

        assertEquals(1, result.size());
        assertEquals(DIR, result.get(0).getStoryDirName());
        assertEquals("测试小说", result.get(0).getNovelTitle());
        assertEquals(5, result.get(0).getChapterCount());
        assertTrue(result.get(0).isActiveJob());
    }

    @Test
    void listChapters_returnsMetadata() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(storyRepository.readChapterNumbers(STORY_DIR)).thenReturn(List.of(1, 2));
        ChapterContentEntity ch1 = new ChapterContentEntity();
        ch1.setChapterNo(1);
        ch1.setTitle("开端");
        ch1.setContent("内容一百字");
        when(storyRepository.readChapter(STORY_DIR, 1)).thenReturn(ch1);
        ChapterContentEntity ch2 = new ChapterContentEntity();
        ch2.setChapterNo(2);
        ch2.setTitle("发展");
        ch2.setContent("另一些内容");
        when(storyRepository.readChapter(STORY_DIR, 2)).thenReturn(ch2);

        List<ChapterMetaDTO> result = service.listChapters(DIR);

        assertEquals(2, result.size());
        assertEquals("开端", result.get(0).getTitle());
    }

    @Test
    void listChapters_invalidDir_throwsNoStoryData() throws Exception {
        when(storyRepository.resolveStoryDirectory("bad"))
                .thenThrow(new RuntimeException("目录不存在"));

        AppException e = assertThrows(AppException.class, () -> service.listChapters("bad"));
        assertEquals(cn.novel.yonren.types.enums.ResponseCode.NO_STORY_DATA.getCode(), e.getCode());
    }

    @Test
    void readChapter_returnsContent() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        ChapterContentEntity entity = new ChapterContentEntity();
        entity.setChapterNo(3);
        entity.setTitle("高潮");
        entity.setContent("正文内容");
        when(storyRepository.readChapter(STORY_DIR, 3)).thenReturn(entity);

        ChapterContentDTO dto = service.readChapter(DIR, 3);

        assertEquals(3, dto.getChapterNo());
        assertEquals("高潮", dto.getTitle());
        assertEquals("正文内容", dto.getContent());
    }

    @Test
    void readChapter_missing_throwsChapterNotFound() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(storyRepository.readChapter(STORY_DIR, 99)).thenReturn(null);

        AppException e = assertThrows(AppException.class, () -> service.readChapter(DIR, 99));
        assertEquals(cn.novel.yonren.types.enums.ResponseCode.CHAPTER_NOT_FOUND.getCode(), e.getCode());
    }

    // ==================== 导出成书（分章 ZIP） ====================

    @Test
    void exportBook_txtReturnsPerChapterZipPayload() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(bookExportService.exportChapters(eq(STORY_DIR), eq(BookFormat.TXT))).thenReturn(
                BookExport.builder()
                        .fileName("示例书-分章TXT-2章-20261011.zip")
                        .fileBytes(new byte[]{1, 2, 3})
                        .format(BookFormat.TXT)
                        .chapterCount(2)
                        .effectiveChars(100L)
                        .novelTitle("示例书")
                        .build());

        cn.novel.yonren.api.dto.ExportFilePayloadDTO book = service.exportBook(DIR, "txt");

        assertEquals("示例书-分章TXT-2章-20261011.zip", book.fileName());
        assertArrayEquals(new byte[]{1, 2, 3}, book.fileBytes());
    }

    @Test
    void exportBook_docxReturnsPerChapterZip() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(bookExportService.exportChapters(eq(STORY_DIR), eq(BookFormat.DOCX))).thenReturn(
                BookExport.builder()
                        .fileName("示例书-分章DOCX-2章-20261011.zip")
                        .fileBytes(new byte[]{9, 8})
                        .format(BookFormat.DOCX)
                        .chapterCount(2)
                        .novelTitle("示例书")
                        .build());

        cn.novel.yonren.api.dto.ExportFilePayloadDTO book = service.exportBook(DIR, "docx");

        assertArrayEquals(new byte[]{9, 8}, book.fileBytes());
        assertTrue(book.fileName().endsWith(".zip"));
    }

    @Test
    void exportBook_withoutChapters_throwsNoStoryData() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(bookExportService.exportChapters(eq(STORY_DIR), any())).thenReturn(null);

        AppException e = assertThrows(AppException.class, () -> service.exportBook(DIR, "txt"));
        assertEquals(cn.novel.yonren.types.enums.ResponseCode.NO_STORY_DATA.getCode(), e.getCode());
        assertTrue(e.getInfo().contains("还没有可导出的章节"));
    }

    @Test
    void exportBook_unsupportedFormat_rejectedWithoutCallingService() throws Exception {
        // pdf 是非法格式；zip 是旧参数，随单文件导出一起退役（三种合法格式的响应本就是 zip）
        for (String illegal : new String[]{"pdf", "zip"}) {
            AppException e = assertThrows(AppException.class, () -> service.exportBook(DIR, illegal));
            assertEquals(cn.novel.yonren.types.enums.ResponseCode.ILLEGAL_PARAMETER.getCode(), e.getCode(), illegal);
        }
        verify(bookExportService, never()).exportChapters(any(), any());
    }

    @Test
    void saveChapter_activeJob_throwsConflict() {
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(false);

        ChapterSaveRequestDTO request = new ChapterSaveRequestDTO();
        request.setContent("新内容");

        AppException e = assertThrows(AppException.class,
                () -> service.saveChapter(DIR, 1, request));
        assertEquals(cn.novel.yonren.types.enums.ResponseCode.ACTIVE_JOB_CONFLICT.getCode(), e.getCode());
    }

    @Test
    void saveChapter_blankContent_throwsIllegalParameter() {
        ChapterSaveRequestDTO request = new ChapterSaveRequestDTO();
        request.setContent("");

        AppException e = assertThrows(AppException.class,
                () -> service.saveChapter(DIR, 1, request));
        assertEquals(cn.novel.yonren.types.enums.ResponseCode.ILLEGAL_PARAMETER.getCode(), e.getCode());
    }

    /** 保存默认只落盘：改文风不改情节事实，重算摘要是整章级模型调用，不该随保存自动触发 */
    @Test
    void saveChapter_defaultOnlyPersists_noReflow() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(true);
        when(storyRepository.readChapter(STORY_DIR, 1))
                .thenReturn(new ChapterContentEntity(1, "原标题", "原正文"));
        String content = "正".repeat(1500);

        ChapterSaveRequestDTO request = new ChapterSaveRequestDTO();
        request.setContent(content);

        ChapterSaveResponseDTO dto = service.saveChapter(DIR, 1, request);

        assertTrue(dto.isSaved());
        assertFalse(dto.isSummaryUpdated(), "默认不重建记忆");
        verify(storyRepository).saveHumanEdit(eq(STORY_DIR), any(), any());
        verify(chapterEditService, never()).reflow(any(), anyInt(), any());
    }

    /** 保存不再写待回流标记：改文风不该让下次续写前从本章一路重算到末章 */
    @Test
    void saveChapter_doesNotWritePendingReflowMarker() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(true);
        when(storyRepository.readChapter(STORY_DIR, 1))
                .thenReturn(new ChapterContentEntity(1, "原标题", "原正文"));

        ChapterSaveRequestDTO request = new ChapterSaveRequestDTO();
        request.setContent("正".repeat(1500));
        service.saveChapter(DIR, 1, request);

        ArgumentCaptor<cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.PendingChapterEdit> captor =
                ArgumentCaptor.forClass(cn.novel.yonren.domain.novel.adapter.repository.IStoryRepository.PendingChapterEdit.class);
        verify(storyRepository).saveHumanEdit(eq(STORY_DIR), any(), captor.capture());
        assertNull(captor.getValue(), "保存不承诺摘要稍后跟上，不留下待办");
    }

    /** 显式要求时仍可保存即重建（留给脚本/调试或确实改了大段情节的调用方） */
    @Test
    void saveChapter_explicitReflow_callsReflow() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(true);
        when(storyRepository.readChapter(STORY_DIR, 1))
                .thenReturn(new ChapterContentEntity(1, "原标题", "原正文"));
        String content = "正".repeat(1500);
        when(chapterEditService.reflow(STORY_DIR, 1, content))
                .thenReturn(new ChapterEditService.ReflowResult(true, false, null));

        ChapterSaveRequestDTO request = new ChapterSaveRequestDTO();
        request.setContent(content);
        request.setReflow(true);

        ChapterSaveResponseDTO dto = service.saveChapter(DIR, 1, request);

        assertTrue(dto.isSaved());
        assertTrue(dto.isSummaryUpdated());
        ArgumentCaptor<IStoryRepository.PendingChapterEdit> pending =
                ArgumentCaptor.forClass(IStoryRepository.PendingChapterEdit.class);
        InOrder order = inOrder(storyRepository, chapterEditService);
        order.verify(storyRepository).saveHumanEdit(eq(STORY_DIR), any(), pending.capture());
        order.verify(chapterEditService).reflow(STORY_DIR, 1, content);
        assertEquals(1, pending.getValue().fromChapter(), "待办必须先与正文落盘，失败才能补算");
        assertFalse(pending.getValue().summariesReady());
    }

    @Test
    void saveChapter_explicitReflowFailure_keepsSavedResponse() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(true);
        when(storyRepository.readChapter(STORY_DIR, 1))
                .thenReturn(new ChapterContentEntity(1, "原标题", "原正文"));
        when(chapterEditService.reflow(eq(STORY_DIR), eq(1), any()))
                .thenReturn(new ChapterEditService.ReflowResult(false, false, "回流失败：模型不可用"));
        ChapterSaveRequestDTO request = new ChapterSaveRequestDTO();
        request.setContent("大幅修改后的正文");
        request.setReflow(true);

        ChapterSaveResponseDTO dto = service.saveChapter(DIR, 1, request);

        assertTrue(dto.isSaved(), "模型失败不回滚正文");
        assertFalse(dto.isSummaryUpdated());
        assertTrue(dto.getWarning().contains("模型不可用"));
        verify(storyRepository).saveHumanEdit(eq(STORY_DIR), any(),
                eq(new IStoryRepository.PendingChapterEdit(1, false)));
    }

    @Test
    void saveChapter_preservesExistingTitle() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(true);
        ChapterContentEntity existing = new ChapterContentEntity();
        existing.setChapterNo(1);
        existing.setTitle("原有标题");
        existing.setContent("旧正文");
        when(storyRepository.readChapter(STORY_DIR, 1)).thenReturn(existing);
        String content = "正".repeat(1500);
        when(chapterEditService.reflow(STORY_DIR, 1, content))
                .thenReturn(new ChapterEditService.ReflowResult(true, false, null));

        ChapterSaveRequestDTO request = new ChapterSaveRequestDTO();
        request.setContent(content);
        service.saveChapter(DIR, 1, request);

        ArgumentCaptor<ChapterContentEntity> captor = ArgumentCaptor.forClass(ChapterContentEntity.class);
        verify(storyRepository).saveHumanEdit(eq(STORY_DIR), captor.capture(), any());
        assertEquals("原有标题", captor.getValue().getTitle());
        assertEquals(content, captor.getValue().getContent());
    }

    @Test
    void saveChapter_missingChapter_doesNotCreateIt() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(true);
        ChapterSaveRequestDTO request = new ChapterSaveRequestDTO();
        request.setContent("修改后的正文");

        AppException e = assertThrows(AppException.class, () -> service.saveChapter(DIR, 9, request));

        assertEquals(cn.novel.yonren.types.enums.ResponseCode.CHAPTER_NOT_FOUND.getCode(), e.getCode());
        verify(storyRepository, never()).saveHumanEdit(any(), any(), any());
        verify(jobRegistry).endStoryOperation(DIR);
    }

    @Test
    void saveChapter_rejectsStaleRevisionBeforeWriting() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(true);
        when(storyRepository.readChapter(STORY_DIR, 1))
                .thenReturn(new ChapterContentEntity(1, "原标题", "当前正文"));
        var current = service.readChapter(DIR, 1);
        ChapterSaveRequestDTO request = new ChapterSaveRequestDTO();
        request.setContent("旧页面里的草稿");
        request.setExpectedRevision("stale");

        AppException e = assertThrows(AppException.class, () -> service.saveChapter(DIR, 1, request));
        assertEquals(cn.novel.yonren.types.enums.ResponseCode.CHAPTER_REVISION_CONFLICT.getCode(), e.getCode());
        verify(storyRepository, never()).saveHumanEdit(any(), any(), any());

        request.setExpectedRevision(current.getRevision());
        assertTrue(service.saveChapter(DIR, 1, request).isSaved());
        verify(storyRepository).saveHumanEdit(eq(STORY_DIR), any(), any());
    }

    /**
     * 短正文现在可以保存（语义已变更）。
     *
     * 旧实现用 1500 字生成质量线拦人工保存，导致整章不足 1500 字就改不了——* 实测段落级润色后保存直接 400。现在人工保存只要求非空，1500 仍是生成路径门禁。
     */
    @Test
    void saveChapter_shortContent_nowAllowed() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(true);
        ChapterContentEntity existing = new ChapterContentEntity();
        existing.setChapterNo(1);
        existing.setTitle("原标题");
        existing.setContent("原正文");
        when(storyRepository.readChapter(STORY_DIR, 1)).thenReturn(existing);
        when(chapterEditService.reflow(STORY_DIR, 1, "短正文"))
                .thenReturn(new ChapterEditService.ReflowResult(true, false, null));

        ChapterSaveRequestDTO request = new ChapterSaveRequestDTO();
        request.setContent("短正文");

        ChapterSaveResponseDTO dto = service.saveChapter(DIR, 1, request);

        assertTrue(dto.isSaved(), "短正文不再被 1500 字线拒绝");
        verify(storyRepository).saveHumanEdit(eq(STORY_DIR), any(), any());
    }

    /** reflow=false 与缺省等价：都只落盘，摘要不更新（默认语义已翻转） */
    @Test
    void saveChapter_reflowFalse_skipsReflow() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(true);
        ChapterContentEntity existing = new ChapterContentEntity();
        existing.setChapterNo(1);
        existing.setTitle("原标题");
        when(storyRepository.readChapter(STORY_DIR, 1)).thenReturn(existing);

        ChapterSaveRequestDTO request = new ChapterSaveRequestDTO();
        request.setContent("润色后的正文");
        request.setReflow(false);

        ChapterSaveResponseDTO dto = service.saveChapter(DIR, 1, request);

        assertTrue(dto.isSaved());
        assertFalse(dto.isSummaryUpdated(), "跳过回流时摘要不更新");
        verify(chapterEditService, never()).reflow(any(), anyInt(), any());
    }

    @Test
    void rebuildChapterMemory_reflowsFromDiskContent() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(true);
        ChapterContentEntity stored = new ChapterContentEntity();
        stored.setChapterNo(1);
        stored.setTitle("原标题");
        stored.setContent("落盘正文");
        when(storyRepository.readChapter(STORY_DIR, 1)).thenReturn(stored);
        when(chapterEditService.reflow(STORY_DIR, 1, "落盘正文"))
                .thenReturn(new ChapterEditService.ReflowResult(true, false, null));

        ChapterSaveResponseDTO dto = service.rebuildChapterMemory(DIR, 1);

        assertTrue(dto.isSaved());
        assertTrue(dto.isSummaryUpdated());
        verify(chapterEditService).reflow(STORY_DIR, 1, "落盘正文");
        InOrder order = inOrder(storyRepository, chapterEditService);
        order.verify(storyRepository).writePendingChapterEdit(STORY_DIR,
                new IStoryRepository.PendingChapterEdit(1, false));
        order.verify(chapterEditService).reflow(STORY_DIR, 1, "落盘正文");
        verify(jobRegistry).endStoryOperation(DIR);
    }

    @Test
    void rebuildChapterMemory_preservesEarlierPendingRange() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(true);
        ChapterContentEntity stored = new ChapterContentEntity();
        stored.setChapterNo(3);
        stored.setContent("落盘正文");
        when(storyRepository.readChapter(STORY_DIR, 3)).thenReturn(stored);
        when(storyRepository.readPendingChapterEdit(STORY_DIR))
                .thenReturn(new IStoryRepository.PendingChapterEdit(1, false));
        when(chapterEditService.reflow(STORY_DIR, 3, "落盘正文"))
                .thenReturn(new ChapterEditService.ReflowResult(false, false, "模型失败"));

        ChapterSaveResponseDTO dto = service.rebuildChapterMemory(DIR, 3);

        assertTrue(dto.isSaved());
        assertFalse(dto.isSummaryUpdated());
        verify(storyRepository).writePendingChapterEdit(STORY_DIR,
                new IStoryRepository.PendingChapterEdit(1, false));
        verify(jobRegistry).endStoryOperation(DIR);
    }

    @Test
    void rebuildChapterMemory_failureLeavesPendingMarker() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(true);
        ChapterContentEntity stored = new ChapterContentEntity();
        stored.setChapterNo(1);
        stored.setContent("落盘正文");
        when(storyRepository.readChapter(STORY_DIR, 1)).thenReturn(stored);
        when(chapterEditService.reflow(STORY_DIR, 1, "落盘正文"))
                .thenReturn(new ChapterEditService.ReflowResult(false, false, "模型失败"));

        service.rebuildChapterMemory(DIR, 1);

        verify(storyRepository, never()).writePendingChapterEdit(STORY_DIR, null);
    }

    @Test
    void rebuildChapterMemory_missingChapter_throwsNotFound() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(true);
        when(storyRepository.readChapter(STORY_DIR, 3)).thenReturn(null);

        AppException e = assertThrows(AppException.class, () -> service.rebuildChapterMemory(DIR, 3));

        assertEquals(cn.novel.yonren.types.enums.ResponseCode.CHAPTER_NOT_FOUND.getCode(), e.getCode());
        verify(chapterEditService, never()).reflow(any(), anyInt(), any());
        verify(jobRegistry).endStoryOperation(DIR);
    }

    @Test
    void rebuildChapterMemory_activeJob_throwsConflict() {
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(false);

        AppException e = assertThrows(AppException.class, () -> service.rebuildChapterMemory(DIR, 1));

        assertEquals(cn.novel.yonren.types.enums.ResponseCode.ACTIVE_JOB_CONFLICT.getCode(), e.getCode());
    }

    @Test
    void pendingFacts_returnsQuarantinedFactsByChapter() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        ChapterSummaryEntity summary = ChapterSummaryEntity.builder().chapterNo(5).build();
        summary.setPendingFacts(List.of(
                new ChapterSummaryEntity.StateEntry("赵阔", "已飞升", "正文里根本没有这句话"),
                new ChapterSummaryEntity.StateEntry("古物", "碎裂", "碎成了八瓣")));
        when(storyRepository.readChapterSummaries(STORY_DIR)).thenReturn(List.of(summary));

        List<PendingFactDTO> result = service.pendingFacts(DIR);

        assertEquals(2, result.size());
        assertEquals(5, result.get(0).getChapterNo());
        assertEquals("赵阔", result.get(0).getName());
        assertEquals("正文里根本没有这句话", result.get(0).getEvidence());
        assertEquals("古物", result.get(1).getName());
    }

    @Test
    void factTimeline_returnsEntityHistoryAcrossChapters() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        ChapterSummaryEntity ch1 = ChapterSummaryEntity.builder().chapterNo(1).build();
        ch1.setCharacterStates(List.of(new ChapterSummaryEntity.StateEntry(
                "小陈", "重伤", "小陈咬破舌尖，强行催动古物")));
        ChapterSummaryEntity ch3 = ChapterSummaryEntity.builder().chapterNo(3).build();
        ch3.setCharacterStates(List.of(new ChapterSummaryEntity.StateEntry(
                "小陈", "痊愈", null)));
        ch3.setItemStates(List.of(new ChapterSummaryEntity.StateEntry(
                "古物", "镜面裂开细纹", "镜面裂开一道细纹")));
        when(storyRepository.readChapterSummaries(STORY_DIR)).thenReturn(List.of(ch1, ch3));

        List<FactTimelineDTO> result = service.factTimeline(DIR, "小陈");

        // 精确匹配：仅角色条目命中，按章序排列，证据随条目携带
        assertEquals(2, result.size());
        assertEquals(1, result.get(0).getChapterNo());
        assertEquals("角色", result.get(0).getFactType());
        assertEquals("重伤", result.get(0).getStatus());
        assertEquals("小陈咬破舌尖，强行催动古物", result.get(0).getEvidence());
        assertEquals(3, result.get(1).getChapterNo());
        assertNull(result.get(1).getEvidence());
    }

    @Test
    void factTimeline_fallsBackToContainsWhenExactMisses() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        ChapterSummaryEntity ch1 = ChapterSummaryEntity.builder().chapterNo(1).build();
        ch1.setItemStates(List.of(new ChapterSummaryEntity.StateEntry(
                "古物", "首次显威", null)));
        when(storyRepository.readChapterSummaries(STORY_DIR)).thenReturn(List.of(ch1));

        // 精确名无结果 → 包含匹配回退
        List<FactTimelineDTO> result = service.factTimeline(DIR, "物");

        assertEquals(1, result.size());
        assertEquals("古物", result.get(0).getName());
        assertEquals("物品", result.get(0).getFactType());
        assertEquals("首次显威", result.get(0).getStatus());
    }

    // ==================== 续写准备 ====================

    private static final String RESUME_BIBLE = String.join("\n",
            "小说名称: 示例书",
            "小说类型: 悬疑推理",
            "小说格调: 冷硬悬疑",
            "世界观: 旧港被旧案封锁",
            "叙述视角: 第三人称限知视角",
            "目标读者: 男频",
            "语气基调: 压抑克制",
            "主人公: 林昭，沉物打捞人",
            "故事概述: 林昭捞出焚字纹袖标",
            "章节数量: 5",
            "章节目标: 让读者体验解谜快感",
            "世界ID: novel-shared-01");

    @Test
    void resume_reportsActiveCharacterModeSoFormDoesNotFallBackToOff() throws Exception {
        // 续写表单不提交模式，若这里不回填，下拉会停在第一项 OFF，
        // 用户会误以为"跑过 APPLY 的书被改成了 OFF 且改不回来"。
        var settings = CharacterDepthSettings.defaults("APPLY");
        var profiles = new CharacterDecisionProfileSet(
                1, "rev-1", "a".repeat(64), 1, List.of());
        var execution = new CharacterExecutionContext(2, settings, profiles);
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(storyRepository.readStoryBible(STORY_DIR)).thenReturn(RESUME_BIBLE);
        when(storyRepository.readChapterNumbers(STORY_DIR)).thenReturn(List.of(1, 2));
        when(storyRepository.readStoryMeta(STORY_DIR)).thenReturn(null);
        when(storyRepository.readActiveCharacterExecution(STORY_DIR)).thenReturn(execution);

        StoryResumeDTO dto = service.resume(DIR);

        assertEquals("APPLY", dto.getCharacterDepthMode());
        assertEquals("rev-1", dto.getCharacterProfilesRevision());
        // 展示字段绝不进入提交体：模式仍由服务端按书目录决定
        assertNull(dto.getSetting().getCharacterDepthMode(), "续写请求不能携带模式");
    }

    @Test
    void resume_reportsEffectiveOffWhenLegacyAuthoringOnlyHasAnApplyLabel() throws Exception {
        stubResumeAuthoring(authoringWithCharacterExecution(null));

        StoryResumeDTO dto = service.resume(DIR);

        assertEquals("OFF", dto.getCharacterDepthMode());
        assertNull(dto.getCharacterProfilesRevision());
    }

    @Test
    void resume_reportsProfileRevisionFromEmbeddedExecution() throws Exception {
        var card = new CharacterDecisionProfile("林安", false, "找到走失的搭档", null, null, null, null, null, null);
        var profiles = CharacterDecisionProfileService.adoptAuthor(null, List.of(card), 1);
        var execution = new CharacterExecutionContext(2, CharacterDepthSettings.defaults("APPLY"), profiles);
        stubResumeAuthoring(authoringWithCharacterExecution(execution));

        StoryResumeDTO dto = service.resume(DIR);

        assertEquals("APPLY", dto.getCharacterDepthMode());
        assertEquals(profiles.revision(), dto.getCharacterProfilesRevision());
    }

    private static StoryAuthoringSnapshot authoringWithCharacterExecution(CharacterExecutionContext execution) {
        int schema = execution == null ? StoryAuthoringSnapshot.LEGACY_SCHEMA_VERSION : StoryAuthoringSnapshot.SCHEMA_VERSION;
        var unsigned = new StoryAuthoringSnapshot(schema, "00000000-0000-0000-0000-000000000001", null,
                1, Map.of(), List.of(), "APPLY", execution);
        return new StoryAuthoringSnapshot(schema, unsigned.revision(), StoryAuthoringService.contentHash(unsigned),
                1, Map.of(), List.of(), "APPLY", execution);
    }

    private void stubResumeAuthoring(StoryAuthoringSnapshot authoring) throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(storyRepository.readStoryBible(STORY_DIR)).thenReturn(RESUME_BIBLE);
        when(storyRepository.readChapterNumbers(STORY_DIR)).thenReturn(List.of(1));
        when(storyRepository.readActiveStoryAuthoring(STORY_DIR)).thenReturn(authoring);
    }

    @Test
    void resume_leavesCharacterModeNullWhenNothingFrozen() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(storyRepository.readStoryBible(STORY_DIR)).thenReturn(RESUME_BIBLE);
        when(storyRepository.readChapterNumbers(STORY_DIR)).thenReturn(List.of(1));
        when(storyRepository.readStoryMeta(STORY_DIR)).thenReturn(null);
        when(storyRepository.readActiveCharacterExecution(STORY_DIR)).thenReturn(null);
        when(storyRepository.readActiveStoryAuthoring(STORY_DIR)).thenReturn(null);

        StoryResumeDTO dto = service.resume(DIR);

        // 没冻结过就是 null（前端显示"未知"），不能拿 OFF 冒充"已明确关闭"
        assertNull(dto.getCharacterDepthMode());
        assertNull(dto.getCharacterProfilesRevision());
    }

    @Test
    void resume_characterModeReadFailureDoesNotBreakResume() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(storyRepository.readStoryBible(STORY_DIR)).thenReturn(RESUME_BIBLE);
        when(storyRepository.readChapterNumbers(STORY_DIR)).thenReturn(List.of(1));
        when(storyRepository.readStoryMeta(STORY_DIR)).thenReturn(null);
        when(storyRepository.readActiveCharacterExecution(STORY_DIR)).thenThrow(new IllegalStateException("执行引用损坏"));

        StoryResumeDTO dto = service.resume(DIR);

        // 只是展示字段：读坏了也不能把整条续写准备拖垮
        assertEquals(2, dto.getNextChapterNo());
        assertNull(dto.getCharacterDepthMode());
    }

    @Test
    void resume_returnsFullSettingAndNextChapter() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(storyRepository.readStoryBible(STORY_DIR)).thenReturn(RESUME_BIBLE);
        // 故意乱序：末章章号要取最大值，不能依赖仓储返回顺序
        when(storyRepository.readChapterNumbers(STORY_DIR)).thenReturn(List.of(1, 3, 2, 4));
        when(storyRepository.readStoryMeta(STORY_DIR)).thenReturn(new IStoryRepository.StoryMeta(150));

        StoryResumeDTO dto = service.resume(DIR);

        assertEquals(DIR, dto.getStoryDirName());
        assertEquals("示例书", dto.getNovelTitle());
        assertEquals(4, dto.getLatestChapterNo());
        assertEquals(5, dto.getNextChapterNo());
        assertEquals(4, dto.getExistingChapterCount());
        assertTrue(dto.isSettingAvailable());
        assertTrue(dto.getMissingFields().isEmpty());

        StoryGenerateRequestDTO setting = dto.getSetting();
        assertEquals("示例书", setting.getNovel_title());
        assertEquals("悬疑推理", setting.getTheme());
        assertEquals("旧港被旧案封锁", setting.getWorldSetting());
        assertEquals("林昭，沉物打捞人", setting.getProtagonist());
        assertEquals("让读者体验解谜快感", setting.getChapterGoal());
        // 世界 ID 必须带上：它是系列共享向量集合的键
        assertEquals("novel-shared-01", setting.getWorldId());
        // 续写标记与 sticky 的总章数上限是这条端点存在的理由，缺一个前端都跑不通
        assertEquals(DIR, setting.getResumeStoryDir());
        assertEquals(150, setting.getMaxChapterCount());
        // 批次大小是"这次写几章"，与历史无关：给默认值而不是沿用 bible 里的旧值
        assertEquals(5, setting.getChapterCount());
    }

    @Test
    void resume_namesMissingBibleFieldsInsteadOfLettingSubmitFailBlindly() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        // 老故事的 bible 可能缺字段，而入参校验是一条 or 链、不报具体字段
        when(storyRepository.readStoryBible(STORY_DIR)).thenReturn("小说名称: 只有书名\n");
        when(storyRepository.readChapterNumbers(STORY_DIR)).thenReturn(List.of());
        when(storyRepository.readStoryMeta(STORY_DIR)).thenReturn(null);

        StoryResumeDTO dto = service.resume(DIR);

        assertEquals("只有书名", dto.getNovelTitle());
        assertNull(dto.getLatestChapterNo());
        assertEquals(1, dto.getNextChapterNo(), "还没有章节时应从第 1 章开始");
        assertEquals(0, dto.getExistingChapterCount());
        assertTrue(dto.getMissingFields().contains("语气基调"));
        assertTrue(dto.getMissingFields().contains("章节目标"));
        assertNull(dto.getSetting().getMaxChapterCount(), "读不到 story-meta 就不设上限，不要凭空补默认值");
    }

    @Test
    void resume_toleratesUnreadableStoryMeta() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(storyRepository.readStoryBible(STORY_DIR)).thenReturn(RESUME_BIBLE);
        when(storyRepository.readChapterNumbers(STORY_DIR)).thenReturn(List.of(1));
        when(storyRepository.readStoryMeta(STORY_DIR)).thenThrow(new IllegalStateException("meta 损坏"));

        StoryResumeDTO dto = service.resume(DIR);

        // 总章数读不到只是"不设上限"，不该让整条续写路径崩掉
        assertNull(dto.getSetting().getMaxChapterCount());
        assertEquals(2, dto.getNextChapterNo());
    }

    @Test
    void resume_rejectsUnknownStoryDir() throws Exception {
        when(storyRepository.resolveStoryDirectory("bad")).thenThrow(new IllegalStateException("不存在"));

        AppException ex = assertThrows(AppException.class, () -> service.resume("bad"));

        assertEquals(cn.novel.yonren.types.enums.ResponseCode.NO_STORY_DATA.getCode(), ex.getCode());
    }

    @Test
    void resume_preservesMultiParagraphSettingFields() throws Exception {
        String outline = "第一段：旧港封锁仍在继续。\n\n关键发展:物证比对指向旧仓库\n\n结局方向：旧案重开";
        String goal = "1-5章 重启调查\n6-10章 证据闭环";
        String world = "沿海旧港\n\n  潮汐与封锁令改变居民作息";
        String bible = String.join("\n",
                "小说名称: 示例书",
                "小说类型: 悬疑推理",
                "小说格调: 冷硬悬疑",
                "世界观: " + world,
                "叙述视角: 第三人称限知视角",
                "目标读者: 男频",
                "语气基调: 压抑克制",
                "主人公: 林昭，沉物打捞人",
                "故事概述: " + outline,
                "章节数量: 5",
                "章节目标: " + goal,
                "世界ID: novel-shared-01");
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(storyRepository.readStoryBible(STORY_DIR)).thenReturn(bible);
        when(storyRepository.readChapterNumbers(STORY_DIR)).thenReturn(List.of(1, 2));
        when(storyRepository.readStoryMeta(STORY_DIR)).thenReturn(null);

        StoryResumeDTO dto = service.resume(DIR);

        assertEquals(world, dto.getSetting().getWorldSetting());
        assertEquals(outline, dto.getSetting().getOutline());
        assertEquals(goal, dto.getSetting().getChapterGoal());
        assertTrue(dto.getMissingFields().isEmpty());
        assertEquals(3, dto.getNextChapterNo());
    }

    @Test
    void resume_rejectsAmbiguousBibleWithoutExposingSettingText() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(storyRepository.readStoryBible(STORY_DIR)).thenReturn(String.join("\n",
                "小说名称: 示例书",
                "世界观: 第一候选",
                "叙述视角: 第三人称",
                "世界观: 第二候选"));

        AppException ex = assertThrows(AppException.class, () -> service.resume(DIR));

        assertEquals(cn.novel.yonren.types.enums.ResponseCode.ILLEGAL_PARAMETER.getCode(), ex.getCode());
        assertTrue(ex.getInfo().contains("STORY_BIBLE_AMBIGUOUS"));
        assertTrue(ex.getInfo().contains("世界观"));
        assertFalse(ex.getInfo().contains("第一候选"), "诊断不能回显设定正文");
        assertFalse(ex.getInfo().contains("第二候选"));
        verify(storyRepository, never()).readChapterNumbers(any());
    }

    @Test
    void resume_rejectsDuplicateMetadataLabelsBeforeBuildingSetting() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(storyRepository.readStoryBible(STORY_DIR)).thenReturn(String.join("\n",
                "小说名称: 示例书",
                "章节数量: 5",
                "章节目标: 第一目标",
                "章节数量: 8",
                "世界ID: novel-shared-01"));

        AppException ex = assertThrows(AppException.class, () -> service.resume(DIR));

        assertEquals(cn.novel.yonren.types.enums.ResponseCode.ILLEGAL_PARAMETER.getCode(), ex.getCode());
        assertTrue(ex.getInfo().contains("章节数量"));
        assertTrue(ex.getInfo().contains("章节目标"), "可能被截断的相邻字段也必须报告");
    }

    @Test
    void deleteStory_removesDirectoryAndClearsMemoryCollection() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(true);

        DeleteStoryResponseDTO result = service.deleteStory(DIR);

        assertTrue(result.deleted());
        assertEquals(DIR, result.storyDirName());
        // 先删目录、再清集合：两者都必须发生
        InOrder operations = inOrder(jobRegistry, storyRepository, storyMemoryService);
        operations.verify(jobRegistry).tryBeginStoryOperation(DIR);
        operations.verify(storyRepository).deleteStory(STORY_DIR);
        operations.verify(storyMemoryService).deleteStoryMemory(STORY_DIR);
        operations.verify(jobRegistry).endStoryOperation(DIR);
    }

    @Test
    void deleteStory_rejectsActiveJob_andTouchesNothing() throws Exception {
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(false);

        AppException ex = assertThrows(AppException.class, () -> service.deleteStory(DIR));

        assertEquals(cn.novel.yonren.types.enums.ResponseCode.ACTIVE_JOB_CONFLICT.getCode(), ex.getCode());
        // 守卫先于删除：有活动作业时不得删目录、不得清集合
        verify(storyRepository, never()).deleteStory(any());
        verify(storyMemoryService, never()).deleteStoryMemory(any());
    }

    @Test
    void deleteStory_survivesMemoryClearFailure() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(jobRegistry.tryBeginStoryOperation(DIR)).thenReturn(true);
        // 集合清理内部 fail-soft（只 WARN 不抛）；即便它抛，删除结果也不该变红——// 本用例锁定"目录删除是主体"这一语义
        org.mockito.Mockito.doThrow(new RuntimeException("集合清理失败"))
                .when(storyMemoryService).deleteStoryMemory(STORY_DIR);

        DeleteStoryResponseDTO result = service.deleteStory(DIR);

        assertTrue(result.deleted());
        verify(storyRepository).deleteStory(STORY_DIR);
    }

    @Test
    void workbenchProjectsNarrativeEventsStageDecisionAndDiagnostics() throws Exception {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "chapterMemoryService",
                new cn.novel.yonren.domain.novel.service.armory.memory.ChapterMemoryService(
                        new cn.novel.yonren.domain.novel.service.armory.memory.ForeshadowPriorityService()));
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(storyRepository.readChapterNumbers(STORY_DIR)).thenReturn(List.of(1));
        String body = "第1章 高息单\n\n周秀兰决定明日先去查问集资单据。";
        var ch1 = new ChapterContentEntity(1, "高息单", body);
        var ms1 = cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript.of(ch1);
        when(storyRepository.readChapter(STORY_DIR, 1)).thenReturn(ch1);

        var s1 = ChapterSummaryEntity.builder()
                .chapterNo(1).title("高息单").manuscriptHash(ms1.hash())
                .eventCandidates(List.of(
                        new cn.novel.yonren.domain.novel.model.valobj.narrative.EventCandidate(
                                null, cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange.Kind.OPEN,
                                "集资单据是否合规", "周秀兰决定明日先去查问集资单据。",
                                "EXPLICIT_NARRATION", "决定明日先去查问集资单据",
                                null, null, null, null, null, null),
                        new cn.novel.yonren.domain.novel.model.valobj.narrative.EventCandidate(
                                null, cn.novel.yonren.domain.novel.model.valobj.narrative.EventChange.Kind.OPEN,
                                "无效候选", "正文中不存在这句话",
                                "EXPLICIT_NARRATION", "不存在", null, null, null, null, null, null)))
                .build();
        var prior = cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeReplay.through(List.of(), 0);
        var bound = cn.novel.yonren.domain.novel.service.armory.narrative.EventEvidenceBinder.bind(List.of(), prior, s1, ms1);
        var dec = new cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision(
                cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision.Scope.STAGE,
                "stage-1", 1, 1, ms1.hash(),
                cn.novel.yonren.domain.novel.model.valobj.narrative.StageDecision.Verdict.CONTINUE,
                null, List.of(), List.of(), List.of(), "CARRY_ACROSS_WINDOW", null, "dk-1",
                true, null, null, false, "STAGE_TRANSITION_OBSERVE");
        s1.setNarrativeFrame(cn.novel.yonren.domain.novel.service.armory.narrative.NarrativeFrameBuilder.build(
                prior, s1, ms1, bound.definitions(), bound.changes(), List.of(dec), "narrative-v1"));

        var stage = cn.novel.yonren.domain.novel.model.entity.StageBlueprintEntity.builder().stageNo(1).startChapter(1).endChapter(10)
                .stageGoal("核实集资风险").exitConditions(List.of("周秀兰完成核实")).stageDecision(dec).build();
        when(storyRepository.readChapterSummaries(STORY_DIR)).thenReturn(List.of(s1));
        when(storyRepository.readStageBlueprints(STORY_DIR)).thenReturn(List.of(stage));
        when(storyRepository.readQualityDebts(STORY_DIR)).thenReturn(List.of());
        when(storyRepository.readStoryBible(STORY_DIR)).thenReturn("书名：《测试书》\n故事概述：测试");

        cn.novel.yonren.api.dto.StoryWorkbenchDTO wb = service.workbench(DIR);
        org.junit.jupiter.api.Assertions.assertNotNull(wb.getNarrative());
        assertEquals(1, wb.getNarrative().getFramedChapterCount());
        assertEquals(1, wb.getNarrative().getOpenEventCount());
        assertFalse(wb.getNarrative().isHasHistoryCorruption());
        assertEquals(1, wb.getNarrative().getEvents().size());
        assertEquals("集资单据是否合规", wb.getNarrative().getEvents().get(0).question());
        assertEquals(1, wb.getNarrative().getDiagnostics().size());
        assertEquals("CANDIDATE_REJECTED", wb.getNarrative().getDiagnostics().get(0).category());
        org.junit.jupiter.api.Assertions.assertNotNull(wb.getNarrative().getStage());
        org.junit.jupiter.api.Assertions.assertNotNull(wb.getNarrative().getStage().getLatestDecision());
        assertEquals("CONTINUE", wb.getNarrative().getStage().getLatestDecision().verdict());
        assertEquals("STAGE_TRANSITION_OBSERVE", wb.getNarrative().getStage().getLatestDecision().executionBlockedReason());
    }

    @Test
    void miniArcWorkbenchShowsLatestCommittedArcReviewFactsAndSourcesWithoutSpanOrOutcome() throws Exception {
        when(storyRepository.resolveStoryDirectory(DIR)).thenReturn(STORY_DIR);
        when(storyRepository.readChapterNumbers(STORY_DIR)).thenReturn(List.of(1, 2, 3));
        when(storyRepository.readStoryMeta(STORY_DIR)).thenReturn(new IStoryRepository.StoryMeta(0, "MINI_ARC"));
        when(storyRepository.readQualityDebts(STORY_DIR)).thenReturn(List.of());
        when(storyRepository.readStoryBible(STORY_DIR)).thenReturn("故事概述：测试小幕");

        var s1 = ChapterSummaryEntity.builder().chapterNo(1).title("一").summary("一章概述").build();
        var s2 = ChapterSummaryEntity.builder().chapterNo(2).title("二").summary("二章概述")
                .arcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(1).brief("第一幕实写回顾")
                        .progress(List.of(ChapterSummaryEntity.ArcProgress.builder().outlineRef("租铺")
                                .outcome("谈成只租不卖").chapterNo(2).build()))
                        .build()).build();
        s2.setFactChanges(List.of(new ChapterSummaryEntity.ArcFactChange("租铺约定", "AGREEMENT", "只租不卖", "SET",
                "只租不卖", 2, "2-1", null, 1, 1)));
        s2.setStoryClock(cn.novel.yonren.domain.novel.model.valobj.plan.StoryClock.builder()
                .elapsedDays(3).displayTime("2002年6月10日 周一").build());
        s2.setTimePoint("2002年6月10日 周一");
        s2.setTimePointScope("CURRENT");
        var s3 = ChapterSummaryEntity.builder().chapterNo(3).title("三").summary("第三幕未完前已提交章").build();
        // 让 s3 属于第二幕的幕末，或直接验证最近一幕是 s2（先测试只有一幕已完成）
        s3.setArcReview(ChapterSummaryEntity.ArcReview.builder().startChapter(3).brief("第二幕刚交付回顾").build());
        when(storyRepository.readChapterSummaries(STORY_DIR)).thenReturn(List.of(s1, s2, s3));

        var wb = service.workbench(DIR);
        verify(storyRepository).recoverChapterCommit(STORY_DIR);
        assertEquals("MINI_ARC", wb.getPlanningMode());
        var arc = wb.getMiniArc();
        assertTrue(arc != null);
        assertTrue(arc.isReviewBased());
        assertEquals(3, arc.getStartChapter());
        assertEquals(3, arc.getEndChapter());
        assertEquals("第二幕刚交付回顾", arc.getBrief());
        assertNull(arc.getEstimatedSpan());
        assertNull(arc.getResultCriteria());
        assertNull(arc.getOutcome());
        assertTrue(arc.getFacts().stream().anyMatch(f -> "只租不卖".equals(f.value())
                && Integer.valueOf(2).equals(f.chapterNo())), "有效设定带来源章继续展示");

        // 纯旧格式小幕记录保留旧展示
        var legacyArcStart = ChapterSummaryEntity.ArcStart.builder().goal("旧目标").estimatedSpan(6)
                .resultCriteria("旧信号").build();
        var l1 = ChapterSummaryEntity.builder().chapterNo(1).summary("旧一").arcStart(legacyArcStart).build();
        when(storyRepository.readChapterNumbers(STORY_DIR)).thenReturn(List.of(1));
        when(storyRepository.readChapterSummaries(STORY_DIR)).thenReturn(List.of(l1));
        var wbLegacy = service.workbench(DIR);
        assertTrue(wbLegacy.getMiniArc() != null);
        assertFalse(wbLegacy.getMiniArc().isReviewBased());
        assertEquals(Integer.valueOf(6), wbLegacy.getMiniArc().getEstimatedSpan());
        assertEquals("旧目标", wbLegacy.getMiniArc().getGoal());
    }
}
