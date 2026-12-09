package com.example.orders.returns;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** What a photo must be before it goes to Camunda's document store. */
class ReturnPhotoServiceTest {

  private final CamundaClient camunda = mock(CamundaClient.class);
  private final ReturnPhotoRepository repository = mock(ReturnPhotoRepository.class);
  private final ReturnService returns = mock(ReturnService.class);
  private final ReturnPhotoService service = new ReturnPhotoService(camunda, repository, returns);

  private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0};
  private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0};

  private ReturnEntity ret(ReturnStatus status, Long key) {
    ReturnEntity r = mock(ReturnEntity.class);
    when(r.getReturnId()).thenReturn("RET-1");
    when(r.getStatus()).thenReturn(status);
    when(r.getProcessInstanceKey()).thenReturn(key);
    when(returns.get("RET-1")).thenReturn(r);
    return r;
  }

  @Test
  void recognisesPicturesByTheirFirstBytes() {
    assertThat(ReturnPhotoService.imageType(JPEG)).isEqualTo("image/jpeg");
    assertThat(ReturnPhotoService.imageType(PNG)).isEqualTo("image/png");
    assertThat(ReturnPhotoService.imageType("GIF89a...".getBytes())).isEqualTo("image/gif");
    assertThat(ReturnPhotoService.imageType("RIFF\0\0\0\0WEBPVP8 ".getBytes())).isEqualTo("image/webp");
    assertThat(ReturnPhotoService.imageType("<svg onload=alert(1)>".getBytes())).isNull();
    assertThat(ReturnPhotoService.imageType("%PDF-1.7".getBytes())).isNull();
    assertThat(ReturnPhotoService.imageType(new byte[] {(byte) 0xFF})).isNull();
  }

  @Test
  void fileNamesAreCleanedAndGetTheRealExtension() {
    assertThat(ReturnPhotoService.cleanFileName("C:\\Users\\me\\Kratzer am Gehäuse.jpeg", "image/jpeg"))
        .isEqualTo("Kratzer-am-Geh-use.jpg");
    assertThat(ReturnPhotoService.cleanFileName("../../evil.html", "image/png")).isEqualTo("evil.png");
    assertThat(ReturnPhotoService.cleanFileName(null, "image/webp")).isEqualTo("photo.webp");
    assertThat(ReturnPhotoService.cleanFileName("...", "image/gif")).isEqualTo("photo.gif");
    assertThat(ReturnPhotoService.cleanFileName("a".repeat(300) + ".png", "image/png")).hasSize(104);
  }

  @Test
  void onlyPicturesAreAccepted() {
    ret(ReturnStatus.AWAITING_ITEM, 7L);
    assertThatThrownBy(() -> service.add("RET-1", "notes.txt", "hello".getBytes()))
        .isInstanceOfSatisfying(PhotoProblemException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
    assertThatThrownBy(() -> service.add("RET-1", "empty.png", new byte[0]))
        .isInstanceOf(PhotoProblemException.class);
    verifyNoInteractions(camunda);
  }

  @Test
  void aClosedReturnTakesNoPhotos() {
    ret(ReturnStatus.REFUNDED, 7L);
    assertThatThrownBy(() -> service.add("RET-1", "dent.png", PNG))
        .isInstanceOf(ReturnConflictException.class).hasMessageContaining("REFUNDED");
    verifyNoInteractions(camunda);
  }

  @Test
  void atMostFivePhotosPerReturn() {
    ret(ReturnStatus.INSPECTING, 7L);
    when(repository.countByReturnId("RET-1")).thenReturn(5L);
    assertThatThrownBy(() -> service.add("RET-1", "dent.png", PNG))
        .isInstanceOf(ReturnConflictException.class).hasMessageContaining("at most 5");
    verifyNoInteractions(camunda);
  }

  @Test
  void referencesUseCamundasDocumentFormat() {
    when(repository.findByReturnIdOrderByUploadedAtAsc("RET-1")).thenReturn(java.util.List.of(
        new ReturnPhotoEntity("PH-1", "RET-1", "doc-1", "in-memory", "abc", "dent.png", "image/png", 9)));
    var refs = service.references("RET-1");
    assertThat(refs).hasSize(1);
    assertThat(refs.get(0)).containsEntry("camunda.document.type", "camunda")
        .containsEntry("documentId", "doc-1").containsEntry("storeId", "in-memory").containsEntry("contentHash", "abc");
    @SuppressWarnings("unchecked")
    var metadata = (java.util.Map<String, Object>) refs.get(0).get("metadata");
    assertThat(metadata).containsEntry("contentType", "image/png").containsEntry("fileName", "dent.png");
  }
}
